"""Read the legacy schema and construct a deterministic, reviewable import plan."""
import collections
import datetime as dt
import hashlib
import json
import uuid
from zoneinfo import ZoneInfo

from documents import EMPTY_DOCUMENT, normalize
from legacy_address import validate_document

PERMISSION = {"READ": 1, "COMMENT": 2, "READ_WRITE": 3, "FULL_CONTROL": 3}
COMMENT_ACTIONS = ["article:read", "article:comment", "article:edit"]


def as_json(value):
    return json.dumps(value, default=str, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def digest(value):
    return hashlib.sha256(as_json(value).encode()).hexdigest()


def make_id(*parts):
    return str(uuid.uuid5(uuid.NAMESPACE_URL, as_json(parts)))


def query(conn, sql, args=None):
    with conn.cursor() as cur:
        cur.execute(sql, args)
        return cur.fetchall()


def table_shape(conn):
    rows = query(conn, """SELECT TABLE_NAME AS table_name, COLUMN_NAME AS column_name, COLUMN_TYPE AS column_type,
                          IS_NULLABLE AS nullable, COLUMN_DEFAULT AS column_default, EXTRA AS extra,
                          COLLATION_NAME AS collation_name
                          FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
                          ORDER BY TABLE_NAME, ORDINAL_POSITION""")
    if not rows:
        raise ValueError("The database has no visible schema.")
    result = collections.defaultdict(dict)
    for row in rows:
        result[row["table_name"]][row["column_name"]] = row
    return result


def read(conn, shape, table, columns=None):
    if table not in shape:
        raise ValueError(f"Required table absent: {table}")
    if columns is None:
        fields = "*"
    else:
        actual = {name.casefold(): name for name in shape[table]}
        missing = [name for name in columns if name.casefold() not in actual]
        if missing:
            raise ValueError(f"{table}: required fields missing: " + ", ".join(sorted(missing)))
        fields = ", ".join(f"`{actual[name.casefold()]}` AS `{name}`" for name in columns)
    return query(conn, f"SELECT {fields} FROM `{table}` ORDER BY id")


USERS = "id user_name status mobile email description create_by update_by create_time update_time row_version".split()
ROLES = "id role_code role_name status description create_by update_by create_time update_time row_version".split()
ARTICLES = "id author title summary cover catalog_id content_json is_delete is_public create_by update_by create_time update_time order_id article_type".split()
DIRECTORIES = "id name father_id order_id create_by update_by create_time update_time is_delete".split()
RELATIONS = "id source target binding_type create_by create_time".split()
SHARES = "id resource_type resource_id target_type target_user target_role permission article_permission".split()
SITE_FIELDS = """id name module type website_order website_status logo_url module_url request_type resolve_type
                 information_url formatter data_path field_mapping condition_path condition_value request_headers
                 logo_request_headers request_body proxy""".split()
TARGET_COLUMNS = {
    "arte_rbac_user": USERS + ["password", "security_epoch"], "arte_rbac_role": ROLES,
    "arte_platform_audit": ["details"],
    "arte_platform_principal_identity": "subject_id provider external_user_id external_created_at created_at retired_at version".split(),
    "arte_platform_tenant": "id name type personal_subject_id state created_by version auth_epoch created_at updated_at".split(),
    "arte_platform_workspace": "id tenant_id name description state created_by version auth_epoch created_at updated_at".split(),
    "arte_platform_tenant_member": "id tenant_id subject_id role state generation version".split(),
    "arte_platform_workspace_member": "id tenant_id workspace_id subject_id subject_digest workspace_created_at role state generation version".split(),
    "arte_platform_tenant_policy": "tenant_id personal_template_version rules members_may_create_workspace policy_schema_version role_preset_version version".split(),
    "arte_platform_workspace_policy": "tenant_id workspace_id rules policy_schema_version role_preset_version version".split(),
    "arte_platform_workspace_preference": "subject_id default_tenant_id default_workspace_id favorites version".split(),
    "arte_platform_membership_invitation": "id tenant_id workspace_id target_subject_id issued_by role state expires_at accepted_member_id version".split(),
    "arte_platform_resource_access": "resource_key tenant_id workspace_id resource_type resource_id payload acl_version".split(),
    "arte_platform_resource_grant": "id resource_key source_identity_digest payload version".split(),
    "arte_article_folder": "id tenant_id workspace_id parent_id name sort_rank state version created_by updated_by created_at updated_at".split(),
    "arte_article_document": "id tenant_id workspace_id state title author_display current_revision version created_by updated_by created_at updated_at".split(),
    "arte_article_revision": "article_id revision_no tenant_id workspace_id document_schema digest_version converter_version canonical_json plain_text content_digest metadata_snapshot origin_kind created_by created_at".split(),
    "arte_article_location": "article_id tenant_id workspace_id folder_id sort_rank version membership_generation updated_at".split(),
    "arte_article_search_work": "kind resource_id tenant_id workspace_id source_version state attempts run_at fencing".split(),
    "arte_home_website_info": SITE_FIELDS,
}


class Planner:
    def __init__(self, config, source, target, bridge):
        self.options = config
        self.source = source
        self.target = target
        self.bridge = bridge
        self.src = table_shape(source)
        self.dst = table_shape(target)
        self.modules = config["modules"]
        self.namespace = config["source"]["sourceId"]
        self.errors = []
        self.warnings = []
        self.skipped = collections.Counter()
        self.changes = collections.Counter()
        self.source_signatures = {}

    def source_rows(self, table, fields=None):
        rows = read(self.source, self.src, table, fields)
        self.source_signatures[table] = digest(rows)
        excluded = set(self.options["exclude"].get(table, ()))
        missing = excluded - {row["id"] for row in rows}
        if missing:
            self.warnings.append({"table": table, "unmatched_excluded_ids": sorted(missing)})
        self.skipped[f"{table}:explicit"] += sum(row["id"] in excluded for row in rows)
        return [row for row in rows if row["id"] not in excluded]

    def id(self, kind, *parts):
        return make_id(self.namespace, kind, *parts)

    def issue(self, table, old, reason, **details):
        self.errors.append({"table": table, "source_id": old, "reason": reason, **details})

    def target_account_birth(self, value):
        # The application matches a TIMESTAMP selected as a LocalDateTime
        # against the DATETIME in the identity binding. Import queries use UTC.
        if self.dst["arte_rbac_user"]["create_time"]["column_type"].startswith("timestamp"):
            zone = ZoneInfo(self.options["target"]["accountIdentityTimeZone"])
            return value.replace(tzinfo=dt.timezone.utc).astimezone(zone).replace(tzinfo=None)
        return value

    def selected(self, rows, key, selection):
        ids = selection["ids"]
        usernames = selection.get("usernames", [])
        missing_ids = set(ids) - {row["id"] for row in rows} - set(self.options["exclude"].get(key, []))
        missing_names = set(usernames) - {row.get("user_name") for row in rows}
        for ident in sorted(missing_ids):
            self.issue(key, ident, "requested ID absent")
        if missing_names:
            self.errors.append({"table": key, "reason": "requested names absent or excluded", "count": len(missing_names)})
        return [row for row in rows if selection["mode"] == "all" or row["id"] in ids or row.get("user_name") in usernames]

    def accounts(self):
        source_rows = self.source_rows("arte_rbac_user", USERS)
        self.source_users = {row["user_name"]: row for row in source_rows}
        chosen = self.selected(source_rows, "arte_rbac_user", self.options["users"]["selection"]) if self.modules["users"] else []
        live = read(self.target, self.dst, "arte_rbac_user", USERS)
        by_name = {row["user_name"].casefold(): row for row in live}
        by_mobile = {row["mobile"]: row for row in live}
        by_email = {row["email"].casefold(): row for row in live}
        used = {row["id"] for row in live}
        protected = used | {row["id"] for row in chosen}
        next_id = max(protected, default=0) + 1
        mappings = {}
        seen_targets = set()
        for item in self.options["users"]["existingAccountMappings"]:
            if not isinstance(item, dict) or set(item) != {"sourceUsername", "targetUsername"}:
                raise ValueError("Each existing account mapping needs sourceUsername and targetUsername.")
            username, target_name = item["sourceUsername"], item["targetUsername"]
            if username in mappings or target_name.casefold() in seen_targets:
                raise ValueError("Account mapping must be one to one.")
            if username not in self.source_users and username not in {row["user_name"] for row in chosen}:
                raise ValueError("Mapped source account absent or excluded.")
            if target_name.casefold() not in by_name:
                raise ValueError("Mapped target account absent.")
            mappings[username] = by_name[target_name.casefold()]
            seen_targets.add(target_name.casefold())
        for username in mappings:
            if username not in {row["user_name"] for row in chosen}:
                chosen.append(self.source_users[username])
        result = {}
        for row in sorted(chosen, key=lambda r: r["id"]):
            username = row["user_name"]
            subject = self.id("subject", row["id"])
            target = mappings.get(username) or by_name.get(username.casefold())
            if target is not None:
                bindings = query(self.target, """SELECT subject_id,external_created_at,retired_at
                    FROM arte_platform_principal_identity WHERE provider='arte-rbac' AND external_user_id=%s""",
                                 (str(target["id"]),))
                known = len(bindings) == 1 and bindings[0]["subject_id"] == subject
                if username not in mappings and not known:
                    self.issue("arte_rbac_user", row["id"], "target login exists without an explicit identity mapping")
                    continue
                if target["status"] != "1" or (bindings and (bindings[0]["retired_at"]
                        or bindings[0]["external_created_at"] != self.target_account_birth(target["create_time"]))):
                    self.issue("arte_rbac_user", row["id"], "mapped identity is inactive or binding does not match account birth")
                    continue
                subject = bindings[0]["subject_id"] if bindings else subject
                result[username] = {**row, "target_id": target["id"], "target_name": target["user_name"],
                                    "subject": subject, "new": False, "bind": not bindings}
                continue
            if row["mobile"] in by_mobile or row["email"].casefold() in by_email:
                self.issue("arte_rbac_user", row["id"], "mobile/email collision with a different target account")
                continue
            if row["status"] != "1":
                self.issue("arte_rbac_user", row["id"], "selected account is inactive")
                continue
            ident = row["id"]
            if ident in used:
                ident = next_id
                next_id += 1
                self.changes["user_ids_remapped"] += 1
            if ident >= 2**63:
                raise ValueError("No target account ID remains.")
            result[username] = {**row, "target_id": ident, "target_name": username, "subject": subject, "new": True, "bind": True}
            used.add(ident)
        return result

    def roles(self):
        if not self.modules["roles"]:
            return []
        source = self.source_rows("arte_rbac_role", ROLES)
        chosen = self.selected(source, "arte_rbac_role", self.options["roles"]["selection"])
        target = read(self.target, self.dst, "arte_rbac_role", ROLES)
        by_code = {row["role_code"].casefold(): row for row in target}
        by_name = {row["role_name"].casefold(): row for row in target}
        result = []
        for row in chosen:
            code, name = row["role_code"].casefold(), row["role_name"].casefold()
            if code in by_code or name in by_name:
                if by_code.get(code) is None or by_code[code] != by_name.get(name) or by_code[code]["status"] != row["status"]:
                    self.issue("arte_rbac_role", row["id"], "role code/name/status conflict")
                continue
            result.append(row)
        return result

    def ancestry(self, row, catalogs):
        chain, seen = [], set()
        parent = row["catalog_id"]
        while parent:
            if parent in seen:
                raise ValueError(f"directory cycle at source ID {parent}")
            seen.add(parent)
            entry = catalogs.get(parent)
            if entry is None or entry["is_delete"]:
                raise ValueError(f"missing, deleted or excluded directory {parent}")
            chain.append(entry)
            parent = entry["father_id"]
        return chain

    def article_rows(self, accounts, public):
        if not self.modules["articles"]:
            return [], []
        catalogs = {row["id"]: row for row in self.source_rows("arte_rt_catalog", DIRECTORIES)}
        articles, folders = [], {}
        seen_overrides = set()
        rules = self.options["articles"]
        selected = set(rules["selectionIds"])
        for row in self.source_rows("arte_rt_article", ARTICLES):
            old = row["id"]
            if selected and old not in selected:
                self.skipped["article:outside_selection"] += 1
                continue
            if row["is_delete"]:
                self.skipped["article:deleted"] += 1
                continue
            name = row["create_by"]
            owner = accounts.get(name)
            if owner is None:
                self.skipped["article:owner_outside_scope"] += 1
                self.warnings.append({"table": "arte_rt_article", "source_id": old, "reason": "author outside migration scope"})
                continue
            if row["author"] != name:
                self.issue("arte_rt_article", old, "author and creator differ; ownership requires review")
                continue
            if row["is_public"] and public is None and rules["publicArticleDestination"] != "personal":
                self.issue("arte_rt_article", old, "public article requires an explicit destination")
                continue
            scope = public if row["is_public"] and public is not None else owner["scope"]
            if scope is None:
                self.issue("arte_rt_article", old, "personal workspace is unavailable")
                continue
            legacy = row["content_json"]
            if legacy is None:
                if rules["missingBody"] == "skip":
                    self.skipped["article:missing_body"] += 1
                    continue
                if rules["missingBody"] == "fail":
                    self.issue("arte_rt_article", old, "missing JSON body")
                    continue
                legacy = as_json(EMPTY_DOCUMENT)
            try:
                chain = self.ancestry(row, catalogs)
            except ValueError as error:
                if rules["missingDirectory"] == "skip":
                    self.skipped["article:missing_directory"] += 1
                    continue
                if rules["missingDirectory"] == "fail":
                    self.issue("arte_rt_article", old, str(error))
                    continue
                chain = []
            article_id = self.id("article", old)
            self.changes["articles_entering_body_validation"] += 1
            override = rules["overrides"].get(old, {})
            if override:
                seen_overrides.add(old)
            try:
                document, edits = normalize(legacy, article_id, self.bridge.schema, rules["dropLegacyCommentMarks"], override.get("urls"))
                validated, url_edits = validate_document(
                    self.bridge, document, row["title"], row["summary"], override.get("cover", row["cover"] or None),
                    row["article_type"], rules["legacyUrlFallback"], article_id)
                edits.update(url_edits)
            except (ValueError, AttributeError, TypeError, RecursionError) as error:
                reason = str(error)
                if not reason.startswith(("Stored ", "Duplicate nodeId", "Legacy mention", "Configured source URL")):
                    reason = "legacy document cannot be normalized"
                self.issue("arte_rt_article", old, reason)
                continue
            if "error" in validated:
                self.issue("arte_rt_article", old, validated["reason"], path=validated.get("path", []))
                continue
            self.changes.update(edits)
            parent = None
            if self.modules["directories"]:
                for folder in reversed(chain):
                    ident = self.id("folder", scope["workspace"], folder["id"])
                    folders.setdefault(ident, {"id": ident, "scope": scope, "parent": parent, "row": folder})
                    parent = ident
            articles.append({"id": article_id, "source": row, "owner": owner, "scope": scope,
                             "directory": parent, "ancestors": [entry["id"] for entry in chain],
                             "validated": validated, "edits": edits})
        for ident in set(rules["overrides"]) - seen_overrides:
            self.issue("arte_rt_article", ident, "configured override does not refer to an eligible article")
        for ident in sorted(selected - {a["source"]["id"] for a in articles}):
            self.issue("arte_rt_article", ident, "selected article was not successfully planned")
        return articles, list(folders.values())

    def share_rows(self, accounts, articles):
        if not self.modules["articleShares"]:
            return [], []
        active_users = {row["user_name"] for row in query(
            self.source, "SELECT user_name FROM arte_rbac_user WHERE status='1'")}
        rules = self.options["sharing"]
        shares = collections.defaultdict(list)
        for row in self.source_rows("arte_rt_share", SHARES):
            shares[row["resource_type"], row["resource_id"]].append(row)
        roles = collections.defaultdict(set)
        if rules["expandLegacyRoleRecipients"]:
            active_roles = {row["role_code"] for row in self.source_rows("arte_rbac_role", ROLES) if row["status"] == "1"}
            for relation in self.source_rows("arte_rbac_relation", RELATIONS):
                if relation["binding_type"] == "user_to_role" and relation["target"] in active_roles:
                    roles[relation["target"]].add(relation["source"])
        maximum = {"READ": 1, "COMMENT": 2, "EDIT": 3}[rules["maximumArticlePermission"]]
        result, deferred = [], []
        for article in articles:
            original = article["source"]
            if original["is_public"]:
                continue
            combined = shares["ARTICLE", original["id"]] + [item for cid in article["ancestors"] for item in shares["CATALOG", cid]]
            recipients = {}
            for share in combined:
                permission = share["permission"] if share["resource_type"] == "ARTICLE" else share["article_permission"] or "READ"
                if permission not in PERMISSION:
                    self.issue("arte_rt_share", share["id"], "unknown legacy article permission")
                    continue
                names = {share["target_user"]} if share["target_type"] == "USER" else roles[share["target_role"]]
                for name in names - {None, original["create_by"]}:
                    if name not in active_users:
                        self.skipped["share:inactive_or_missing_account"] += 1
                        continue
                    recipients[name] = max(recipients.get(name, 0), min(maximum, PERMISSION[permission]))
            for name, permission in sorted(recipients.items()):
                receiver = accounts.get(name)
                entry = {"article_source_id": original["id"], "recipient": name, "actions": COMMENT_ACTIONS[:permission]}
                if receiver is None:
                    deferred.append(entry)
                else:
                    result.append({**entry, "article": article, "account": receiver})
        return result, deferred
