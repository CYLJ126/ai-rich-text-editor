#!/usr/bin/env python3
"""Offline legacy-to-current ARTE migration for deploy-initialized MySQL."""
import argparse
import collections
import contextlib
import hashlib
import json
import os
import sys
from pathlib import Path

import pymysql
import yaml

from bridge import Bridge, DEFAULT_JAR
from config import connection_settings, load, open_database, secret
from personal_data import enabled_tables, plan_personal_data
from plan import RELATIONS, ROLES, SITE_FIELDS, Planner, as_json, digest, query, read
from storage import Store


def implementation_digest():
    scripts = sorted(Path(__file__).resolve().parent.glob("*.py"))
    scripts.append(Path(__file__).resolve().with_name("RuntimeBridge.java"))
    return digest([(path.name, hashlib.sha256(path.read_bytes()).hexdigest()) for path in scripts])


def rbac_plan(planner, accounts, roles):
    if not (planner.modules["rbacBindings"] or planner.modules["menuGrants"]):
        return []
    available_roles = {r["role_code"] for r in read(planner.target, planner.dst, "arte_rbac_role", ROLES)} | {
        r["role_code"] for r in roles}
    legacy_roles = {r["role_code"] for r in planner.source_rows("arte_rbac_role", ROLES)}
    menus = {row["menu_code"] for row in query(planner.target, "SELECT menu_code FROM arte_rbac_menu WHERE status=1")}
    operations = {f'{row["menu_code"]}:{row["operation_code"]}' for row in query(
        planner.target, "SELECT menu_code,operation_code FROM arte_rbac_menu_operation WHERE status=1")}
    supported_menus = {r["menu_code"] for r in planner.source_rows("arte_rbac_menu", ["id", "menu_code"])}
    supported_ops = {f'{r["menu_code"]}:{r["operation_code"]}' for r in planner.source_rows(
        "arte_rbac_menu_operation", ["id", "menu_code", "operation_code"])}
    planned = []
    for row in planner.source_rows("arte_rbac_relation", RELATIONS):
        kind = row["binding_type"]
        if kind == "user_to_role":
            if not planner.modules["rbacBindings"] or row["target"] not in legacy_roles & available_roles:
                continue
        elif kind in {"user_to_menu", "role_to_menu"}:
            if not planner.modules["menuGrants"] or row["target"] not in menus & supported_menus:
                continue
        elif kind in {"user_to_operation", "role_to_operation"}:
            if not planner.modules["rbacBindings"] or row["target"] not in operations & supported_ops:
                continue
        else:
            continue
        if kind.startswith("user_"):
            if row["source"] not in accounts:
                continue
            row = {**row, "source": accounts[row["source"]]["target_name"]}
        elif row["source"] not in legacy_roles & available_roles:
            continue
        planned.append(row)
    return planned


def inventory_fingerprint(conn, shape, extra_tables=()):
    tables = [
        ("arte_rbac_user", "id,user_name,status,mobile,email,create_time,update_time,row_version,security_epoch", "id"),
        ("arte_rbac_role", "id,role_code,role_name,status,row_version", "id"),
        ("arte_rbac_menu", "id,menu_code,status,row_version", "id"),
        ("arte_rbac_menu_operation", "id,menu_code,operation_code,status,row_version", "id"),
        ("arte_rbac_relation", "id,source,target,binding_type", "id"),
        ("arte_platform_principal_identity", "*", "subject_id"),
        ("arte_platform_workspace_preference", "*", "subject_id"),
        ("arte_platform_tenant", "*", "id"),
        ("arte_platform_workspace", "*", "id"),
        ("arte_platform_tenant_member", "*", "id"),
        ("arte_platform_workspace_member", "*", "id"),
        ("arte_platform_tenant_policy", "*", "tenant_id"),
        ("arte_platform_workspace_policy", "*", "workspace_id"),
        ("arte_platform_membership_invitation", "*", "id"),
        ("arte_platform_resource_access", "resource_key,acl_version,payload", "resource_key"),
        ("arte_platform_resource_grant", "id,version,source_identity_digest,payload", "id"),
        ("arte_article_folder", "*", "id"),
        ("arte_article_document", "*", "id"),
        ("arte_article_revision", "article_id,revision_no,content_digest,metadata_snapshot", "article_id,revision_no"),
        ("arte_article_location", "*", "article_id"),
        ("arte_home_website_info", "*", "id"),
        ("arte_platform_personal_policy_template", "*", "version"),
        ("arte_platform_personal_policy_template_head", "*", "id"),
    ]
    tables.extend((table, "*", "id") for table in extra_tables)
    return digest([shape, [query(conn, f"SELECT {columns} FROM `{table}` ORDER BY {order}")
                           for table, columns, order in tables]])


def check_websites(planner, store, websites, *, require_present=False):
    verified = 0
    for row in websites:
        existing = store.get("arte_home_website_info", {"id": row["id"]})
        if existing is None:
            if require_present:
                planner.issue("arte_home_website_info", row["id"], "Target website row is missing")
            continue
        try:
            store._compare("arte_home_website_info", existing, {k: v for k, v in row.items() if k != "id"})
            verified += 1
        except ValueError:
            planner.issue("arte_home_website_info", row["id"], "Existing target website row differs from source")
    return verified


def selected_checks(store, articles, shares_only=False):
    issues = []
    for article in articles:
        row = store.get("arte_article_document", {"id": article["id"]})
        if shares_only:
            scope = article["scope"]
            if (row is None or row["created_by"] != article["owner"]["subject"] or row["state"] != "ACTIVE"
                    or row["tenant_id"] != scope["tenant"] or row["workspace_id"] != scope["workspace"]
                    or row["access_restriction_mode"] != "UNRESTRICTED"):
                issues.append({"table": "arte_rt_article", "source_id": article["source"]["id"],
                               "reason": "Sharing requires a matching active imported article without new access restrictions."})
            continue
        if row is None:
            continue
        rev = store.get("arte_article_revision", {"article_id": article["id"], "revision_no": 1})
        location = store.get("arte_article_location", {"article_id": article["id"]})
        if (row["current_revision"] != 1 or row["version"] != 1 or row["state"] != "ACTIVE"
                or row["created_by"] != article["owner"]["subject"] or row["title"] != article["source"]["title"]
                or rev is None or rev["content_digest"] != article["validated"]["digest"]
                or rev["canonical_json"] != article["validated"]["json"] or location is None
                or location["folder_id"] != article["directory"]):
            issues.append({"table": "arte_rt_article", "source_id": article["source"]["id"],
                           "reason": "previous import differs from the current plan"})
    return issues


def verify_import(store, accounts, articles, folders, *, check_initial_epochs=False):
    counts = collections.Counter()
    for account in accounts.values():
        profile = store.get("arte_rbac_user", {"id": account["target_id"]})
        binding = store.get("arte_platform_principal_identity", {"subject_id": account["subject"]})
        if profile and binding and profile["user_name"] == account["target_name"] and binding["retired_at"] is None:
            counts["accounts"] += 1
        if check_initial_epochs and account["new"]:
            if profile and profile.get("security_epoch") == 0:
                counts["initial_account_epochs"] += 1
            else:
                store.planner.issue("arte_rbac_user", account["id"], "New target account security_epoch must be 0",
                                    target_id=account["target_id"])
        if account["scope"] is not None and store.member(account["scope"], account["subject"]):
            counts["personal_workspaces"] += 1
    for article in articles:
        row = store.get("arte_article_document", {"id": article["id"]})
        if row is not None:
            counts["articles"] += 1
    for folder in folders:
        if store.get("arte_article_folder", {"id": folder["id"]}):
            counts["folders"] += 1
    for issue in selected_checks(store, articles):
        store.planner.errors.append(issue)
    if (counts["accounts"] != len(accounts) or counts["articles"] != len(articles)
            or counts["folders"] != len(folders)
            or counts["personal_workspaces"] != sum(a["scope"] is not None for a in accounts.values())):
        store.planner.errors.append({"reason": "Target counts do not match the plan", "actual": counts})
    return dict(counts)


def write_report(path, report):
    if path is not None:
        flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL
        descriptor = os.open(path, flags, 0o600)
        with os.fdopen(descriptor, "w", encoding="utf-8") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
    print(json.dumps({"plan": report["plan"], "target": report["target"], "counts": report["counts"],
                      "blocking": len(report["blocking"]), "warnings": len(report["warnings"])}, ensure_ascii=False))


def run(args):
    cfg = load(args.config)
    source_settings = connection_settings(cfg["source"], args.prompt_passwords)
    target_settings = connection_settings(cfg["target"], args.prompt_passwords)
    boundary = lambda settings: [settings["host"].lower(), settings["port"], settings["database"]]
    if boundary(source_settings) == boundary(target_settings):
        raise ValueError("Source and target must be different databases.")
    if args.phase == "apply" and not args.expect_plan:
        raise ValueError("apply requires the approved digest from a dry-run (--expect-plan).")
    if args.shares_only and not cfg["modules"]["articleShares"]:
        raise ValueError("--shares-only requires modules.articleShares.")
    if args.report is not None and args.report.exists():
        raise ValueError("Report path already exists.")
    with contextlib.closing(open_database(source_settings, True)) as source, \
            contextlib.closing(open_database(target_settings, args.phase != "apply")) as target, Bridge(args.app_jar) as bridge:
        planner = Planner(cfg, source, target, bridge)
        store = Store(planner)
        store.ensure_target()
        if args.phase == "apply":
            lock = "arte-migration:" + hashlib.sha256(as_json(boundary(target_settings)).encode()).hexdigest()[:48]
            if query(target, "SELECT GET_LOCK(%s,0) AS acquired", (lock,))[0]["acquired"] != 1:
                raise ValueError("Another migration is already using this target.")
        accounts = planner.accounts()
        for account in accounts.values():
            account["scope"] = store.scope(account)
        public = store.preflight_public(accounts)
        roles = planner.roles()
        articles, folders = planner.article_rows(accounts, public)
        shares, deferred = planner.share_rows(accounts, articles)
        rbac = rbac_plan(planner, accounts, roles)
        websites = planner.source_rows("arte_home_website_info", SITE_FIELDS) if cfg["modules"]["websiteInfo"] else []
        check_websites(planner, store, websites)
        if args.shares_only:
            personal_modules = {**planner.modules, "personalTags": False, "stickyNotes": False}
        else:
            personal_modules = planner.modules
        personal_data = plan_personal_data(planner, accounts, personal_modules)
        for table in cfg["exclude"]:
            if table not in planner.source_signatures:
                planner.source_rows(table, ["id"])
        only_shared = list({e["article"]["id"]: e["article"] for e in shares}.values())
        planner.errors.extend(selected_checks(store, only_shared if args.shares_only else articles, args.shares_only))
        target_hash = inventory_fingerprint(target, planner.dst, enabled_tables(personal_modules))
        plan_hash = digest(dict(config=cfg, source=boundary(source_settings), target=boundary(target_settings),
                                schema=digest(planner.src), release=bridge.release, source_rows=planner.source_signatures,
                                implementation=implementation_digest(), target_baseline=target_hash,
                                shares_only=args.shares_only,
                                revisions=[(a["id"], a["validated"]["digest"], a["validated"]["metadata"]) for a in articles]))
        waiting = collections.Counter()
        for entry in shares:
            entry["status"] = store.share_status(entry)
            waiting[entry["status"]] += 1
        report = {
            "plan": plan_hash, "release_sha256": bridge.release,
            "source": cfg["source"]["database"], "target": cfg["target"]["database"], "phase": args.phase,
            "shares_only": args.shares_only,
            "counts": dict(accounts=len(accounts), roles_to_insert=len(roles), articles=len(articles),
                           folders=len(folders), public_articles=sum(a["scope"]["public"] for a in articles),
                           personal_articles=sum(not a["scope"]["public"] for a in articles),
                           shares=len(shares), deferred_shares=len(deferred), shares_by_status=dict(waiting),
                           rbac_bindings=len(rbac), websites=len(websites), **personal_data.counts()),
            "blocking": planner.errors, "warnings": planner.warnings,
            "skipped": dict(planner.skipped), "conversions": dict(planner.changes),
            "identity_map": [{"source_id": a["id"], "target_id": a["target_id"], "target_subject_id": a["subject"]}
                             for a in accounts.values()],
            "articles": [{"source_id": a["source"]["id"], "target_id": a["id"], "schema": a["validated"]["schema"],
                          "content_digest": a["validated"]["digest"], "edits": a["edits"]} for a in articles],
            "private_shares": [{k: v for k, v in item.items() if k not in {"article", "account"}} for item in shares],
            "deferred_shares": deferred,
            "personal_data_id_map": personal_data.mappings(),
        }
        if args.phase == "apply":
            if args.expect_plan != plan_hash:
                planner.errors.append({"reason": "Approved plan differs from the current inputs. Run dry-run again."})
            if not planner.errors:
                try:
                    if not args.shares_only:
                        password = secret(cfg["users"], "resetPasswordEnv", args.prompt_passwords) if any(
                            a["new"] for a in accounts.values()) else None
                        store.write_accounts(accounts, password)
                        store.write_roles(roles)
                        for scope in store._scopes.values():
                            store.write_scope(scope)
                        for folder in folders:
                            store.write_folder(folder)
                        for article in articles:
                            store.write_article(article, accounts)
                        store.write_personal_data(personal_data)
                    for entry, item in zip(shares, report["private_shares"]):
                        item["status"] = store.share_status(entry, write=True)
                    for row in websites if not args.shares_only else []:
                        store.put("arte_home_website_info", {"id": row["id"]},
                                  {key: value for key, value in row.items() if key != "id"})
                    for row in rbac if not args.shares_only else []:
                        converted_time = store.source_time("arte_rbac_relation", "create_time", row["create_time"])
                        store.put("arte_rbac_relation", {key: row[key] for key in ("source", "target", "binding_type")},
                                  dict(create_by=row["create_by"], create_time=converted_time), compare=())
                    if not args.shares_only:
                        report["verified_counts"] = {
                            **verify_import(store, accounts, articles, folders, check_initial_epochs=True),
                            **personal_data.verify(store),
                            "websites": check_websites(planner, store, websites, require_present=True)}
                    if planner.errors:
                        target.rollback()
                    else:
                        target.commit()
                        report["committed"] = True
                        report["counts"]["written_rows"] = store.new_rows
                        report["counts"]["shares_by_status"] = dict(collections.Counter(
                            row["status"] for row in report["private_shares"]))
                except (pymysql.MySQLError, ValueError, RuntimeError) as error:
                    target.rollback()
                    planner.errors.append({"reason": f"Target write rolled back: MySQL error {error.args[0]}"
                                           if isinstance(error, pymysql.MySQLError) else str(error)})
        elif args.phase == "verify":
            if not args.shares_only:
                report["verified_counts"] = {
                    **verify_import(store, accounts, articles, folders), **personal_data.verify(store),
                    "websites": check_websites(planner, store, websites, require_present=True)}
            if waiting["eligible"]:
                planner.errors.append({"reason": "Eligible private grants are missing", "count": waiting["eligible"]})
            if waiting["auto_accept_eligible"]:
                planner.errors.append({"reason": "Eligible visitor memberships are missing",
                                       "count": waiting["auto_accept_eligible"]})
        source.rollback()
        if not report.get("committed"):
            target.rollback()
        write_report(args.report, report)
        return 2 if planner.errors else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", nargs="?", default="dry-run", choices=("dry-run", "apply", "verify"))
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--app-jar", type=Path, default=DEFAULT_JAR)
    parser.add_argument("--report", type=Path, help="new local JSON report path (created with mode 0600)")
    parser.add_argument("--expect-plan", help="required approved SHA-256 digest for apply")
    parser.add_argument("--prompt-passwords", action="store_true")
    parser.add_argument("--shares-only", action="store_true", help="apply only existing private article sharing")
    args = parser.parse_args()
    try:
        return run(args)
    except pymysql.MySQLError as error:
        print(f"MySQL error {error.args[0]} during {args.phase}; no data was committed by this failure.", file=sys.stderr)
    except yaml.YAMLError:
        print("Invalid migration YAML.", file=sys.stderr)
    except (OSError, ValueError, RuntimeError) as error:
        print(str(error), file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main())
