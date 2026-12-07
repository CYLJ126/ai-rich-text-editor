"""Read environment-specific values and explicit source primary-key exclusions."""
import copy
import os
import re
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit
from zoneinfo import ZoneInfo

import pymysql
import yaml

DIRECTORY = Path(__file__).resolve().parent
PERSONAL_TABLES = {"arte_base_tag", "arte_dw_sticky", "arte_base_tag_relation"}
SOURCE_TABLES = {
    "arte_rbac_user", "arte_rbac_role", "arte_rbac_relation", "arte_rbac_menu",
    "arte_rbac_menu_operation", "arte_rt_article", "arte_rt_catalog",
    "arte_rt_share", "arte_home_website_info",
} | PERSONAL_TABLES


class UniqueYaml(yaml.SafeLoader):
    def construct_mapping(self, node, deep=False):
        self.flatten_mapping(node)
        mapping = {}
        for key, value in node.value:
            k = self.construct_object(key, deep=deep)
            if k in mapping:
                raise ValueError(f"Duplicate YAML field: {k}")
            mapping[k] = self.construct_object(value, deep=deep)
        return mapping


def read_yaml(path):
    with path.open(encoding="utf-8") as handle:
        result = yaml.load(handle, Loader=UniqueYaml)
    if not isinstance(result, dict):
        raise ValueError("Expected a YAML mapping.")
    return result


def merge(base, custom, path=""):
    result = copy.deepcopy(base)
    for k, value in custom.items():
        if k not in base and path != "exclude.":
            raise ValueError(f"Unknown configuration field {path}{k}")
        if path == "exclude.":
            if k not in SOURCE_TABLES or not isinstance(value, dict) or value.keys() - {"ids", "file"}:
                raise ValueError(f"Unsupported exclusion {k}")
            result[k] = value
        elif isinstance(base[k], dict):
            if not isinstance(value, dict):
                raise ValueError(f"Expected mapping for {path}{k}")
            result[k] = merge(base[k], value, f"{path}{k}.")
        elif not isinstance(value, type(base[k])):
            raise ValueError(f"Wrong value type for {path}{k}")
        else:
            result[k] = value
    return result


def source_id(value):
    if isinstance(value, bool) or not re.fullmatch(r"[0-9]{1,19}", str(value)):
        raise ValueError("Source IDs must be positive decimal integers.")
    number = int(value)
    if not 0 < number < 2**63:
        raise ValueError("Source ID is outside signed BIGINT range.")
    return number


def personal_id_mappings(config, path):
    file = config["personalData"]["idMappingsFile"]
    raw = read_yaml(path.parent / file) if file else {}
    if raw and (raw.keys() != {"tables"} or not isinstance(raw["tables"], dict)):
        raise ValueError("The personal data ID mappings file must contain a tables mapping.")
    result = {}
    for table, mappings in raw.get("tables", {}).items():
        if table not in PERSONAL_TABLES or not isinstance(mappings, dict):
            raise ValueError(f"Unsupported personal data ID mapping for {table}.")
        rows = {}
        for source, target in mappings.items():
            source, target = source_id(source), source_id(target)
            if source in rows or target >= 2**31:
                raise ValueError(f"Invalid ID mapping for {table}, source {source}.")
            rows[source] = target
        if len(set(rows.values())) != len(rows):
            raise ValueError(f"Target ID mappings for {table} must be one to one.")
        result[table] = rows
    return result


def load(path):
    path = path.resolve()
    raw = read_yaml(path)
    defaults = read_yaml(DIRECTORY / "配置示例.yaml")
    defaults["exclude"] = {}
    config = merge(defaults, raw)
    if config["configVersion"] != 1:
        raise ValueError("Unknown configuration version.")
    if not config["source"]["sourceId"] or config["source"]["sourceId"].startswith("replace-"):
        raise ValueError("Set a stable source.sourceId.")
    ZoneInfo(config["source"]["localDateTimeZone"])
    ZoneInfo(config["target"]["accountIdentityTimeZone"])
    for section in ("users", "roles"):
        if config[section]["selection"]["mode"] not in {"allowlist", "all"}:
            raise ValueError(f"Unsupported {section} selection mode.")
        config[section]["selection"]["ids"] = sorted(set(map(source_id, config[section]["selection"]["ids"])))
    for name in ("includeHistory", "includeComments", "includeTags"):
        if config["articles"][name]:
            raise ValueError(f"This legacy adapter does not support {name}.")
    choices = [
        ("users", "idCollision", {"allocate_new_id"}),
        ("articles", "missingBody", {"fail", "skip", "empty"}),
        ("articles", "missingDirectory", {"fail", "root", "skip"}),
        ("articles", "mediaLinks", {"keep_original_url"}),
        ("articles", "legacyUrlFallback", {"fail", "preserve_text"}),
        ("articles", "publicArticleDestination", {"require_explicit_destination", "personal"}),
        ("sharing", "recipients", {"migrated_or_explicitly_mapped_users"}),
        ("sharing", "maximumArticlePermission", {"READ", "COMMENT", "EDIT"}),
        ("sharing", "missingMembership", {"auto_accept", "wait_for_acceptance", "report_only"}),
    ]
    for section, key, accepted in choices:
        if config[section][key] not in accepted:
            raise ValueError(f"Unsupported {section}.{key}")
    selection_file = config["articles"]["selectionIdsFile"]
    if selection_file:
        lines = (path.parent / selection_file).read_text(encoding="utf-8-sig").splitlines()
        ids = [source_id(line.partition("#")[0].strip()) for line in lines if line.partition("#")[0].strip()]
        if not ids or len(ids) != len(set(ids)):
            raise ValueError("Article selection file must contain unique IDs and cannot be empty.")
        config["articles"]["selectionIds"] = sorted(ids)
    else:
        config["articles"]["selectionIds"] = []
    if config["spaces"]["public"]["visibility"] != "assigned_members_only":
        raise ValueError("Only named member access is supported for public-space imports.")
    override_file = config["articles"]["overridesFile"]
    overrides = read_yaml(path.parent / override_file) if override_file else {}
    if overrides and (set(overrides) != {"articles"} or not isinstance(overrides["articles"], dict)):
        raise ValueError("The article overrides file must contain an articles mapping.")
    config["articles"]["overrides"] = {}
    for raw_id, override in overrides.get("articles", {}).items():
        ident = source_id(raw_id)
        if ident in config["articles"]["overrides"] or not isinstance(override, dict) or override.keys() - {"cover", "urls"}:
            raise ValueError(f"Invalid article override for {ident}.")
        if "cover" in override and override["cover"] is not None and not isinstance(override["cover"], str):
            raise ValueError(f"Article {ident}: cover must be a URL or explicit null.")
        urls = override.get("urls", {})
        if not isinstance(urls, dict) or any(not isinstance(k, str) or not k or not isinstance(v, str) or not v
                                             for k, v in urls.items()):
            raise ValueError(f"Article {ident}: url overrides must map old strings to replacement strings.")
        config["articles"]["overrides"][ident] = override
    if not config["articles"]["keepReferencedDirectoriesOnly"]:
        raise ValueError("This adapter imports only directories referenced by selected articles.")
    if not config["articles"]["excludeDeleted"] and config["modules"]["articles"]:
        raise ValueError("This adapter supports only non-deleted articles.")
    if config["modules"]["directories"] and not config["modules"]["articles"]:
        raise ValueError("Directory import requires article import.")
    if config["modules"]["articleShares"] and not config["modules"]["articles"]:
        raise ValueError("Article sharing requires article import.")
    for table, spec in config["exclude"].items():
        values = spec.get("ids", [])
        if not isinstance(values, list):
            raise ValueError(f"{table}: ids must be an array")
        if "file" in spec:
            lines = (path.parent / spec["file"]).read_text(encoding="utf-8-sig").splitlines()
            values += [line.partition("#")[0].strip() for line in lines if line.partition("#")[0].strip()]
        config["exclude"][table] = sorted(set(map(source_id, values)))
    config["personalData"]["idMappings"] = personal_id_mappings(config, path)
    return config


def secret(section, key, interactive=False):
    name = section[key]
    value = os.environ.get(name)
    if value is None and interactive:
        from getpass import getpass
        value = getpass(f"{name}: ")
    if not value:
        raise ValueError(f"Set {name}.")
    return value


def connection_settings(section, interactive=False):
    url = os.environ.get(section["urlEnv"])
    if not url:
        raise ValueError(f"Set {section['urlEnv']}.")
    url = url.removeprefix("jdbc:")
    parsed = urlsplit(url)
    database = section["database"]
    if (parsed.scheme not in {"mysql", "r2dbc"} or not parsed.hostname or parsed.username is not None
            or parsed.fragment or unquote(parsed.path).lstrip("/") != database
            or not re.fullmatch(r"[A-Za-z0-9_]+", database)):
        raise ValueError(f"Invalid URL or database mismatch for {section['urlEnv']}.")
    options = parse_qs(parsed.query)
    if set(options) - {"ssl", "ssl_ca"}:
        raise ValueError("Only ssl and ssl_ca are supported in the MySQL URL query.")
    tls = options.get("ssl", ["off"])[0]
    if tls not in {"off", "verify"} or ("ssl_ca" in options and tls != "verify"):
        raise ValueError("Use ssl=verify for verified TLS, or ssl=off.")
    ssl = {"ca": options["ssl_ca"][0]} if "ssl_ca" in options else {}
    if tls == "verify":
        ssl["check_hostname"] = True
    return dict(host=parsed.hostname, port=parsed.port or 3306, database=database,
                user=secret(section, "usernameEnv"), password=secret(section, "passwordEnv", interactive),
                ssl=ssl if tls == "verify" else None, ssl_disabled=tls == "off",
                charset="utf8mb4", autocommit=False, connect_timeout=12, read_timeout=45,
                cursorclass=pymysql.cursors.DictCursor)


def open_database(settings, readonly):
    conn = pymysql.connect(**settings)
    try:
        with conn.cursor() as cur:
            cur.execute("SET SESSION time_zone='+00:00'")
            cur.execute("SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ")
            if readonly:
                cur.execute("SET SESSION TRANSACTION READ ONLY")
            cur.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT")
            cur.execute("SELECT DATABASE() AS name")
            if cur.fetchone()["name"] != settings["database"]:
                raise ValueError("Unexpected connected database.")
        return conn
    except Exception:
        conn.close()
        raise
