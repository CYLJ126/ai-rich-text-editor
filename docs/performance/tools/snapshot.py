#!/usr/bin/env python3
"""Copy a consistent arte_stable snapshot to the dedicated empty local schema."""
import argparse
import collections
import datetime as dt
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
from urllib.parse import urlsplit

SOURCE = "arte_stable"
TARGET = "arte_test_performance"
INVENTORY = (
    "SELECT TABLE_NAME, TABLE_TYPE, COALESCE(ENGINE,'') FROM information_schema.tables "
    "WHERE TABLE_SCHEMA=DATABASE() ORDER BY TABLE_NAME"
)
DAILYWORK = re.compile(r"daily.?work|^nip_", re.IGNORECASE)
IDENTIFIER = re.compile(r"[A-Za-z0-9_]+")
INSERT = re.compile(rb"^INSERT INTO `([A-Za-z0-9_]+)`")


def properties(path):
    return dict(
        line.strip().split("=", 1) for line in path.read_text().splitlines()
        if line.strip() and not line.lstrip().startswith("#") and "=" in line
    )


def command(container, client, host, port, user, schema, ssl):
    return [
        "docker", "exec", "-i", "--env", "MYSQL_PWD", container, client,
        "--protocol=TCP", "--default-character-set=utf8mb4", f"--ssl-mode={ssl}",
        "-h", host, "-P", str(port), "-u", user, schema,
    ]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--container", default="mysql")
    parser.add_argument("--profile", type=Path, default=Path("backend/profile/app.properties"))
    parser.add_argument("--output", type=Path, required=True, help="New directory under docs/performance/.local")
    parser.add_argument("--password-file", type=Path, default=Path("docs/performance/.local/mysql-password"))
    parser.add_argument("--container-local-root", action="store_true", help="Use container credential for local import")
    parser.add_argument("--apply", action="store_true", help="Import after creating the snapshot")
    args = parser.parse_args()

    os.umask(0o077)
    private = Path("docs/performance/.local").resolve()
    if not args.output.resolve().is_relative_to(private) or args.output.resolve() == private:
        parser.error("--output must be a new directory under docs/performance/.local")
    cfg = properties(args.profile)
    remote_url = urlsplit(cfg["spring.r2dbc.url"].removeprefix("r2dbc:"))
    if remote_url.scheme != "mysql" or remote_url.path != f"/{SOURCE}" or not remote_url.hostname:
        parser.error("source profile must refer to arte_stable")
    source_env = dict(os.environ, MYSQL_PWD=cfg["spring.r2dbc.password"])
    source_sql = command(args.container, "mysql", remote_url.hostname, remote_url.port or 3306,
                         cfg["spring.r2dbc.username"], SOURCE, "PREFERRED")
    source_base = source_sql[:6] + ["mysqldump"] + source_sql[7:]
    local_env = local_sql = None
    if args.apply:
        mapping = subprocess.check_output(
            ["docker", "port", args.container, "3306/tcp"], text=True
        ).splitlines()
        if "127.0.0.1:3306" not in mapping:
            raise SystemExit("Target container must publish MySQL on 127.0.0.1:3306")
        local_user = "arte_test_u"
        if args.container_local_root:
            raw = subprocess.check_output(
                ["docker", "inspect", "--format", "{{json .Config.Env}}", args.container], text=True
            )
            local_user = "root"
            password = next(line.split("=", 1)[1] for line in json.loads(raw)
                            if line.startswith("MYSQL_ROOT_PASSWORD="))
        else:
            password = args.password_file.read_text().rstrip("\r\n")
        local_env = dict(os.environ, MYSQL_PWD=password)
        local_sql = command(args.container, "mysql", "127.0.0.1", 3306, local_user, TARGET, "PREFERRED")
        if sql(local_sql, local_env, INVENTORY):
            raise SystemExit("The local target must be empty before import")

    meta = sql(source_sql, source_env, f"""
        START TRANSACTION READ ONLY;
        {INVENTORY};
        SELECT CONCAT('#triggers=', COUNT(*)) FROM information_schema.triggers WHERE TRIGGER_SCHEMA=DATABASE();
        COMMIT;
    """)
    if not meta or meta[-1] != "#triggers=0":
        raise SystemExit("Unexpected source trigger inventory")
    inventory = [line.split("\t") for line in meta[:-1]]
    if not inventory or any(not IDENTIFIER.fullmatch(name) for name, _, _ in inventory):
        raise SystemExit("Unexpected or empty source table inventory")
    excluded = [name for name, _, _ in inventory if DAILYWORK.search(name)]
    included = [name for name, kind, engine in inventory if name not in excluded
                and kind == "BASE TABLE" and engine == "InnoDB"]
    if len(included) + len(excluded) != len(inventory):
        raise SystemExit("Source has included objects without an InnoDB snapshot path")
    args.output.mkdir(parents=True)
    started = dt.datetime.now(dt.timezone.utc).isoformat()
    path = args.output / "snapshot.sql.gz"
    rows = collections.Counter({name: 0 for name in included})
    digest = hashlib.sha256()
    dump_cmd = source_base + [
        "--single-transaction", "--skip-lock-tables", "--no-tablespaces", "--set-gtid-purged=OFF",
        "--column-statistics=0", "--skip-triggers", "--skip-routines", "--skip-events",
        "--skip-add-drop-table", "--skip-extended-insert", "--hex-blob", "--quick",
        *included,
    ]
    try:
        with subprocess.Popen(dump_cmd, env=source_env, stdout=subprocess.PIPE) as dump:
            with gzip.open(path, "wb", compresslevel=3) as archive:
                for line in dump.stdout:
                    digest.update(line)
                    archive.write(line)
                    match = INSERT.match(line)
                    if match:
                        table = match[1].decode()
                        if table not in rows:
                            raise RuntimeError(f"Unexpected dump table: {table}")
                        rows[table] += 1
            if dump.wait():
                raise RuntimeError("Snapshot export failed")
    except BaseException:
        path.unlink(missing_ok=True)
        raise

    manifest = {
        "sourceSchema": SOURCE, "targetSchema": TARGET, "startedAt": started,
        "snapshotSha256": digest.hexdigest(), "tables": len(rows), "rows": sum(rows.values()),
        "excludedTables": len(excluded), "verifiedImport": False,
    }
    manifest_path = args.output / "manifest.json"
    manifest_path.write_text(json.dumps({**manifest, "counts": rows}, indent=2) + "\n")
    if args.apply:
        if sql(local_sql, local_env, INVENTORY):
            raise SystemExit("Target gained objects during export. Import stopped.")
        with gzip.open(path, "rb") as archive:
            with subprocess.Popen(local_sql, stdin=subprocess.PIPE, env=local_env) as restore:
                shutil.copyfileobj(archive, restore.stdin)
                restore.stdin.close()
                if restore.wait():
                    raise RuntimeError("Import failed. Local target may be partial.")
        actual_tables = [line.split("\t")[0] for line in sql(local_sql, local_env, INVENTORY)]
        if set(actual_tables) != set(included):
            raise RuntimeError("Restored table inventory differs from snapshot")
        counts_sql = " UNION ALL ".join(f"SELECT '{name}', COUNT(*) FROM `{name}`" for name in included)
        counts = {name: int(count) for name, count in
                  (line.split("\t") for line in sql(local_sql, local_env, counts_sql))}
        if rows != counts:
            raise RuntimeError("Restored table counts differ from snapshot")
        manifest["verifiedImport"] = True
        manifest_path.write_text(json.dumps({**manifest, "counts": rows}, indent=2) + "\n")
    print(json.dumps(manifest, indent=2))


def sql(command, env, query):
    return subprocess.check_output(
        command + ["--connect-timeout=10", "--batch", "--skip-column-names", "-e", query],
        env=env, text=True, stdin=subprocess.DEVNULL,
    ).splitlines()


if __name__ == "__main__":
    main()
