"""Write the current ARTE schema using the target runtime's data contracts."""
import hashlib
import json
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo

from plan import TARGET_COLUMNS, as_json, query

UTC = timezone.utc
GUEST_ROLE = 3


class Store:
    def __init__(self, planner):
        self.planner = planner
        self.config = planner.options
        self.conn = planner.target
        self.bridge = planner.bridge
        self.clock = datetime.now(UTC).replace(tzinfo=None)
        self.source_zone = ZoneInfo(self.config["source"]["localDateTimeZone"])
        self.new_rows = 0
        self.verified = 0
        self._scopes = {}

    def source_time(self, table, column, value):
        if not isinstance(value, datetime):
            raise ValueError(f"Invalid time at {table}.{column}")
        if self.planner.src[table][column]["column_type"].startswith("timestamp"):
            return value
        return value.replace(tzinfo=self.source_zone).astimezone(UTC).replace(tzinfo=None)

    def ensure_target(self):
        for table, columns in TARGET_COLUMNS.items():
            missing = set(columns) - self.planner.dst.get(table, {}).keys()
            if missing:
                raise ValueError(f"Target initialization/version mismatch at {table}: missing {', '.join(sorted(missing))}")
        epoch = self.planner.dst["arte_rbac_user"]["security_epoch"]
        if (epoch["column_type"] != "bigint" or epoch["nullable"] != "NO"
                or str(epoch["column_default"]) != "0" or epoch["extra"]):
            raise ValueError("Target arte_rbac_user.security_epoch must be signed BIGINT NOT NULL DEFAULT 0.")
        details = self.planner.dst["arte_platform_audit"]["details"]
        if (details["column_type"] != "json" or details["nullable"] != "YES"
                or details["column_default"] is not None or details["extra"]):
            raise ValueError("Target arte_platform_audit.details must be nullable JSON.")
        check = query(self.conn, """SELECT EXISTS (
              SELECT 1 FROM information_schema.TABLE_CONSTRAINTS tc
              JOIN information_schema.CHECK_CONSTRAINTS cc USING (CONSTRAINT_SCHEMA, CONSTRAINT_NAME)
              WHERE tc.TABLE_SCHEMA = DATABASE() AND tc.TABLE_NAME = 'arte_rbac_user'
                AND tc.CONSTRAINT_NAME = 'chk_rbac_user_security_epoch' AND tc.ENFORCED = 'YES'
                AND REGEXP_REPLACE(cc.CHECK_CLAUSE, '[[:space:]`()]+', '') = 'security_epoch>=0'
            ) AS has_epoch_check""")
        if not check[0]["has_epoch_check"]:
            raise ValueError("Target arte_rbac_user requires an enforced nonnegative security_epoch constraint.")
        templates = query(self.conn, """SELECT p.version,p.rules,p.members_may_create_workspace,
             p.policy_schema_version,p.role_preset_version
             FROM arte_platform_personal_policy_template_head h
             JOIN arte_platform_personal_policy_template p ON p.version=h.version WHERE h.id=1""")
        if len(templates) != 1:
            raise ValueError("Target must be initialized by the current deploy manifest (missing personal template).")
        self.template = templates[0]

    def scope(self, owner, public=None):
        subject = owner["subject"]
        if public is None:
            preferences = query(self.conn, """SELECT default_tenant_id AS tenant, default_workspace_id AS workspace
                      FROM arte_platform_workspace_preference WHERE subject_id=%s""", (subject,))
            if preferences:
                existing = preferences[0]
                scope = {**existing, "owner": subject, "name": "个人空间", "public": False, "existing": True}
            elif self.config["spaces"]["initializePersonalDefault"]:
                scope = dict(tenant=self.planner.id("personal-tenant", subject),
                             workspace=self.planner.id("personal-space", subject),
                             owner=subject, name="个人空间", public=False, existing=False)
            else:
                return None
        else:
            key = public["workspaceName"]
            scope = dict(tenant=self.planner.id("organization", public["organizationName"]),
                         workspace=self.planner.id("organization-space", public["organizationName"], key),
                         owner=subject, name=key, public=True, existing=False)
        self._scopes[scope["workspace"]] = scope
        return scope

    def preflight_public(self, accounts):
        options = self.config["spaces"]["public"]
        if not options["enabled"]:
            return None
        owner = options["ownerUsername"]
        names = [owner] + options["adminUsernames"] + options["memberUsernames"]
        if (len(set(names)) != len(names) or any(name not in accounts for name in names)
                or not 1 <= len(options["organizationName"]) <= 100
                or not 1 <= len(options["workspaceName"]) <= 100):
            raise ValueError("Invalid public workspace member list or name.")
        scope = self.scope(accounts[owner], options)
        scope["organization"] = options["organizationName"]
        scope["members"] = [(accounts[name]["subject"], 0 if name == owner else 1 if name in options["adminUsernames"] else 2)
                            for name in names]
        for row in query(self.conn, "SELECT id FROM arte_platform_workspace WHERE tenant_id=%s AND name=%s",
                         (scope["tenant"], scope["name"])):
            if row["id"] != scope["workspace"]:
                raise ValueError("Public workspace name collides with an existing workspace in the target organization.")
        return scope

    def get(self, table, keys, *, lock=False):
        where = " AND ".join(f"`{key}`=%s" for key in keys)
        suffix = " FOR UPDATE" if lock else ""
        rows = query(self.conn, f"SELECT * FROM `{table}` WHERE {where}{suffix}", tuple(keys.values()))
        if len(rows) > 1:
            raise ValueError(f"{table}: ambiguous target key")
        return rows[0] if rows else None

    def _compare(self, table, present, expected):
        normalized = {key.casefold(): value for key, value in present.items()}
        for key, value in expected.items():
            original = normalized.get(key.casefold())
            equal = (original == value)
            if not equal and isinstance(original, str) and isinstance(value, str) and key in {
                    "rules", "favorites", "metadata_snapshot", "payload"}:
                equal = json.loads(original) == json.loads(value)
            if not equal:
                raise ValueError(f"{table}: existing row differs at {key}")

    def put(self, table, keys, values, *, compare=None, mutable=()):
        current = self.get(table, keys)
        if current is not None:
            expected = values if compare is None else {k: values[k] for k in compare}
            self._compare(table, current, {k: v for k, v in expected.items() if k not in mutable})
            self.verified += 1
            return current
        all_values = {**keys, **values}
        fields = ", ".join(f"`{key}`" for key in all_values)
        parameters = ", ".join("%s" for _ in all_values)
        with self.conn.cursor() as cur:
            cur.execute(f"INSERT INTO `{table}` ({fields}) VALUES ({parameters})", tuple(all_values.values()))
        self.new_rows += 1
        return all_values

    def write_accounts(self, accounts, password):
        for account in accounts.values():
            ident = account["target_id"]
            if account["new"]:
                fields = {key: account[key] for key in ("user_name", "status", "mobile", "email", "description",
                          "create_by", "update_by", "create_time", "update_time", "row_version")}
                encoded = self.bridge.call("password", password=password)
                if "hash" not in encoded:
                    raise ValueError("Current application could not encode the initial password.")
                self.put("arte_rbac_user", {"id": ident}, {**fields, "password": encoded["hash"]})
            if account["bind"]:
                user = self.get("arte_rbac_user", {"id": ident})
                self.put("arte_platform_principal_identity",
                         {"provider": "arte-rbac", "external_user_id": str(ident)},
                         dict(subject_id=account["subject"], external_created_at=self.planner.target_account_birth(user["create_time"]),
                              created_at=self.clock, retired_at=None, version=0),
                         mutable=("created_at",))

    def write_roles(self, roles):
        for role in roles:
            self.put("arte_rbac_role", {"role_code": role["role_code"]},
                     {key: value for key, value in role.items() if key not in {"id", "role_code"}})

    def write_personal_data(self, personal_data):
        for table, rows in personal_data.tables():
            for row in rows:
                self.put(table, {"id": row.target_id}, row.fields)

    def write_scope(self, scope):
        tenant, workspace, owner = scope["tenant"], scope["workspace"], scope["owner"]
        public = scope["public"]
        basics = dict(state=0, created_by=owner, version=0, auth_epoch=0, created_at=self.clock, updated_at=self.clock)
        self.put("arte_platform_tenant", {"id": tenant},
                       dict(name=scope.get("organization", "个人"), type=int(public),
                            personal_subject_id=None if public else owner, **basics),
                       compare=("type", "personal_subject_id", "state"))
        wrow = self.put("arte_platform_workspace", {"id": workspace},
                       dict(tenant_id=tenant, name=scope["name"], description="", **basics),
                       compare=("tenant_id", "state"))
        if wrow["created_by"] != owner and not scope["existing"]:
            raise ValueError("Existing workspace creator differs from the configured owner.")
        common = dict(policy_schema_version=self.template["policy_schema_version"],
                      role_preset_version=self.template["role_preset_version"], version=0)
        rules = json.loads(self.template["rules"])
        if public:
            rules.update(allowedCreationTypes=["article"], extraCreationRoles={}, guestAiAllowed=False,
                         personalCredentialsAllowed=False, allowedProtocols=[], allowedProviders=[],
                         allowedDestinations=[], exportTypes=[], egressTypes=[], shareTargetKinds=[0])
        if "article-folder" not in rules["allowedCreationTypes"] and self.config["modules"]["directories"]:
            rules["allowedCreationTypes"].append("article-folder")
        if "article-attachment" not in rules["allowedCreationTypes"]:
            rules["allowedCreationTypes"].append("article-attachment")
        tenant_policy = self.put("arte_platform_tenant_policy", {"tenant_id": tenant},
            dict(rules=as_json(rules), personal_template_version=None if public else self.template["version"],
                 members_may_create_workspace=False, **common), compare=())
        ws_policy = self.put("arte_platform_workspace_policy", {"tenant_id": tenant, "workspace_id": workspace},
                             dict(rules=tenant_policy["rules"], **common), compare=())
        if self.config["modules"]["articleShares"] or public:
            if any(0 not in json.loads(row["rules"])["shareTargetKinds"] for row in (tenant_policy, ws_policy)):
                raise ValueError("Target workspace policy denies sharing to named accounts.")
        for subject, role in scope.get("members", [(owner, 0)]):
            member = dict(state=0, generation=0, version=0)
            tenant_role = 0 if role == 0 else 2
            self.put("arte_platform_tenant_member", {"tenant_id": tenant, "subject_id": subject},
                     dict(id=self.planner.id("tenant-member", tenant, subject), role=tenant_role, **member),
                     compare=("state", "role"))
            self.put("arte_platform_workspace_member",
                     {"tenant_id": tenant, "workspace_id": workspace, "subject_id": subject},
                     dict(id=self.planner.id("space-member", workspace, subject),
                          subject_digest=hashlib.sha256(subject.encode()).hexdigest(), role=role,
                          workspace_created_at=wrow["created_at"], **member), compare=("state", "role"))
        if not public:
            self.put("arte_platform_workspace_preference", {"subject_id": owner},
                     dict(default_tenant_id=tenant, default_workspace_id=workspace, favorites='{"scopes":[]}', version=0),
                     compare=("default_tenant_id", "default_workspace_id"))

    def memberships(self, scope, subject, *, lock=False):
        tenant_key = {"tenant_id": scope["tenant"], "subject_id": subject}
        workspace_key = {**tenant_key, "workspace_id": scope["workspace"]}
        return (self.get("arte_platform_tenant_member", tenant_key, lock=lock),
                self.get("arte_platform_workspace_member", workspace_key, lock=lock))

    def member(self, scope, subject):
        tenant, workspace = self.memberships(scope, subject)
        if not tenant or not workspace or tenant["state"] or workspace["state"]:
            return None
        return workspace

    def acl(self, scope, kind, ident, owner):
        args = dict(tenant=scope["tenant"], workspace=scope["workspace"], type=kind, resource=ident)
        raw = self.bridge.call("acl", **args)
        self.put("arte_platform_resource_access", {"resource_key": raw["key"]},
                 dict(tenant_id=scope["tenant"], workspace_id=scope["workspace"], resource_type=kind,
                      resource_id=ident, payload=raw["payload"], acl_version=0),
                 compare=("tenant_id", "workspace_id", "resource_type", "resource_id"))
        for action in raw["ownerActions"]:
            self.grant(scope, kind, ident, owner, owner, action, "CREATION")
        return raw["key"]

    def grant(self, scope, kind, ident, owner, subject, action, source):
        member = self.member(scope, subject)
        if member is None:
            raise ValueError("Expected active recipient membership.")
        generation = member["generation"]
        args = dict(tenant=scope["tenant"], workspace=scope["workspace"], type=kind, resource=ident)
        grant_id = self.planner.id("grant", kind, ident, source, subject, generation, action)
        existing = self.get("arte_platform_resource_grant", {"id": grant_id})
        if not existing and source != "CREATION" and generation > 0:
            resource_key = self.bridge.call("acl", **args)["key"]
            prior = query(self.conn, """SELECT payload FROM arte_platform_resource_grant WHERE resource_key=%s
                AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.target.subjectId'))=%s
                AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.action'))=%s""", (resource_key, subject, action))
            for entry in prior:
                value = json.loads(entry["payload"])
                earlier = value["target"].get("membershipGeneration")
                if isinstance(earlier, int) and value.get("sourceOperationId") == self.planner.id(
                        "grant-operation", ident, source, subject, earlier):
                    return "changed"
        if existing:
            existing_payload = json.loads(existing["payload"])
            if existing["version"] != 0 or existing_payload.get("state") not in (0, "ACTIVE"):
                if source == "CREATION":
                    raise ValueError("Existing owner grant was changed.")
                return "changed"
            created = existing_payload["createdAt"]
        else:
            created = self.clock.replace(tzinfo=UTC).isoformat().replace("+00:00", "Z")
        data = self.bridge.call("grant", **args, generation=generation, subject=subject, action=action,
                               issuer=owner, source=source, id=grant_id, at=created,
                               operation=self.planner.id("grant-operation", ident, source, subject, generation))
        self.put("arte_platform_resource_grant", {"id": grant_id}, dict(resource_key=data["key"],
                 source_identity_digest=data["digest"], payload=data["payload"], version=0))
        if not existing and source != "CREATION":
            root = self.get("arte_platform_resource_access", {"resource_key": data["key"]})
            acl_payload = json.loads(root["payload"])
            acl_payload["aclVersion"] = root["acl_version"] + 1
            with self.conn.cursor() as cur:
                cur.execute("""UPDATE arte_platform_resource_access SET acl_version=acl_version+1,payload=%s
                              WHERE resource_key=%s AND acl_version=%s""",
                            (as_json(acl_payload), data["key"], root["acl_version"]))
                if cur.rowcount != 1:
                    raise ValueError("ACL changed concurrently.")
                cur.execute("UPDATE arte_platform_workspace SET auth_epoch=auth_epoch+1 WHERE id=%s",
                            (scope["workspace"],))
        return "ready"

    def write_folder(self, folder):
        row, scope, ident = folder["row"], folder["scope"], folder["id"]
        owner = scope["owner"]
        self.put("arte_article_folder", {"id": ident},
                 dict(tenant_id=scope["tenant"], workspace_id=scope["workspace"], parent_id=folder["parent"],
                      name=row["name"], sort_rank=row["order_id"], state="ACTIVE", version=0, created_by=owner, updated_by=owner,
                      created_at=self.source_time("arte_rt_catalog", "create_time", row["create_time"]),
                      updated_at=self.source_time("arte_rt_catalog", "update_time", row["update_time"])))
        self.acl(scope, "article-folder", ident, owner)
        for subject, _ in scope.get("members", []):
            if subject != owner:
                self.grant(scope, "article-folder", ident, owner, subject, "article-folder:read", "SHARE")

    def write_article(self, article, accounts):
        row, scope, ident, data = article["source"], article["scope"], article["id"], article["validated"]
        owner = article["owner"]["subject"]
        updated_by = accounts.get(row["update_by"], article["owner"])["subject"]
        created = self.source_time("arte_rt_article", "create_time", row["create_time"])
        updated = self.source_time("arte_rt_article", "update_time", row["update_time"])
        span = dict(tenant_id=scope["tenant"], workspace_id=scope["workspace"])
        self.put("arte_article_document", {"id": ident}, dict(**span, state="ACTIVE", title=row["title"],
                 author_display=owner, current_revision=1, version=1, created_by=owner, updated_by=updated_by,
                 created_at=created, updated_at=updated))
        self.put("arte_article_revision", {"article_id": ident, "revision_no": 1},
                 dict(**span, document_schema=data["schema"], digest_version=data["digestVersion"],
                      converter_version=data["converterVersion"], canonical_json=data["json"], plain_text=data["plainText"],
                      content_digest=data["digest"], metadata_snapshot=data["metadata"], origin_kind="IMPORT",
                      created_by=owner, created_at=created))
        self.put("arte_article_location", {"article_id": ident, **span},
                 dict(folder_id=article["directory"], sort_rank=row["order_id"], version=0,
                      membership_generation=0, updated_at=updated))
        self.acl(scope, "article", ident, owner)
        for subject, _ in scope.get("members", []):
            if subject != owner:
                self.grant(scope, "article", ident, owner, subject, "article:read", "SHARE")
        self.put("arte_article_search_work", {"kind": "PRIVATE", "resource_id": ident},
                 dict(**span, source_version=1, state="PENDING", attempts=0, run_at=self.clock, fencing=0),
                 compare=("tenant_id", "workspace_id"))

    def share_status(self, entry, write=False):
        article, account = entry["article"], entry["account"]
        scope = article["scope"]
        subject, owner = account["subject"], article["owner"]["subject"]
        tenant = self.get("arte_platform_tenant", {"id": scope["tenant"]}, lock=write)
        workspace = self.get("arte_platform_workspace", {"tenant_id": scope["tenant"], "id": scope["workspace"]}, lock=write)
        if tenant or workspace or write or scope["existing"]:
            if (not tenant or not workspace or tenant["state"] != 0 or workspace["state"] != 0
                    or tenant["type"] != 0 or tenant["personal_subject_id"] != owner):
                return "scope_requires_review"
            owner_member = self.member(scope, owner)
            if owner_member is None or owner_member["role"] != 0:
                return "scope_requires_review"
            for table, key in (("arte_platform_tenant_policy", {"tenant_id": scope["tenant"]}),
                               ("arte_platform_workspace_policy", {"tenant_id": scope["tenant"], "workspace_id": scope["workspace"]})):
                policy = self.get(table, key)
                if not policy or 0 not in json.loads(policy["rules"])["shareTargetKinds"]:
                    return "scope_requires_review"
        tenant_member, workspace_member = self.memberships(scope, subject, lock=write)
        if tenant_member and workspace_member and tenant_member["state"] == workspace_member["state"] == 0:
            if write:
                return self.write_share(entry)
            generation = workspace_member["generation"]
            existing = [self.get("arte_platform_resource_grant", {
                "id": self.planner.id("grant", "article", article["id"], "SHARE", subject, generation, action)
            }) for action in entry["actions"]]
            if existing and all(row and row["version"] == 0 and json.loads(row["payload"])["state"] == 0 for row in existing):
                return "ready"
            if any(row and row["version"] != 0 for row in existing):
                return "changed_or_revoked"
            return "eligible"
        mode = self.config["sharing"]["missingMembership"]
        if mode == "report_only":
            return "waiting_membership"
        if mode == "auto_accept" and (workspace_member or (tenant_member and tenant_member["state"] != 0)):
            return "changed_or_revoked"
        ident = self.planner.id("visit", scope["workspace"], subject)
        current = self.get("arte_platform_membership_invitation", {"id": ident}, lock=write)
        if current:
            if (current["state"] != 0 or current["expires_at"] <= self.clock
                    or current["tenant_id"] != scope["tenant"] or current["workspace_id"] != scope["workspace"]
                    or current["target_subject_id"] != subject or current["issued_by"] != owner or current["role"] != GUEST_ROLE):
                return "invitation_requires_review"
        suffix = " FOR UPDATE" if write else ""
        other = query(self.conn, """SELECT issued_by,role FROM arte_platform_membership_invitation
                    WHERE tenant_id=%s AND workspace_id=%s AND target_subject_id=%s AND id<>%s
                      AND state=0 AND expires_at>%s""" + suffix,
                      (scope["tenant"], scope["workspace"], subject, ident, self.clock))
        if other:
            if (mode == "auto_accept" or current or len(other) != 1
                    or other[0]["issued_by"] != owner or other[0]["role"] != GUEST_ROLE):
                return "invitation_requires_review"
            return "waiting_acceptance"
        invitation = dict(tenant_id=scope["tenant"], workspace_id=scope["workspace"], target_subject_id=subject,
                          issued_by=owner, role=GUEST_ROLE, expires_at=self.clock + timedelta(days=7))
        if mode == "wait_for_acceptance":
            if current:
                return "waiting_acceptance"
            if not write:
                return "waiting_membership"
            self.put("arte_platform_membership_invitation", {"id": ident},
                     dict(**invitation, state=0, accepted_member_id=None, version=0))
            return "waiting_acceptance"
        if not write:
            return "auto_accept_eligible"
        self.accept_migration_visit(scope, subject, workspace, tenant_member, ident, current, invitation)
        return self.write_share(entry)

    def accept_migration_visit(self, scope, subject, workspace, tenant_member, ident, current, invitation):
        tenant, space = scope["tenant"], scope["workspace"]
        tenant_key = {"tenant_id": tenant, "subject_id": subject}
        initial = dict(role=GUEST_ROLE, state=0, generation=0, version=0)
        if tenant_member is None:
            self.put("arte_platform_tenant_member", tenant_key,
                     dict(id=self.planner.id("tenant-member", tenant, subject), **initial))
        member = self.put("arte_platform_workspace_member", {**tenant_key, "workspace_id": space},
                          dict(id=self.planner.id("space-member", space, subject), **initial,
                               subject_digest=hashlib.sha256(subject.encode()).hexdigest(),
                               workspace_created_at=workspace["created_at"]))
        with self.conn.cursor() as cur:
            if tenant_member is None:
                cur.execute("""UPDATE arte_platform_tenant SET version=version+1,auth_epoch=auth_epoch+1,
                               updated_at=GREATEST(updated_at,%s) WHERE id=%s""", (self.clock, tenant))
            cur.execute("""UPDATE arte_platform_workspace SET version=version+1,auth_epoch=auth_epoch+1,
                           updated_at=GREATEST(updated_at,%s) WHERE tenant_id=%s AND id=%s""", (self.clock, tenant, space))
            if current:
                cur.execute("""UPDATE arte_platform_membership_invitation
                               SET state=1,accepted_member_id=%s,version=version+1
                               WHERE id=%s AND state=0 AND version=%s""", (member["id"], ident, current["version"]))
                if cur.rowcount != 1:
                    raise ValueError("Migration invitation changed concurrently.")
        if not current:
            self.put("arte_platform_membership_invitation", {"id": ident},
                     dict(**invitation, state=1, accepted_member_id=member["id"], version=0))

    def write_share(self, entry):
        article, account = entry["article"], entry["account"]
        statuses = [self.grant(article["scope"], "article", article["id"], article["owner"]["subject"],
                               account["subject"], action, "SHARE") for action in entry["actions"]]
        return "changed_or_revoked" if "changed" in statuses else "ready"
