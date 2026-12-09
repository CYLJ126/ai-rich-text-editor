#!/usr/bin/env python3
"""Restore a verified snapshot into the isolated local performance database."""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess

from snapshot import DAILYWORK, IDENTIFIER, INVENTORY, TARGET, command, sql

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("snapshot", type=Path)
parser.add_argument("--container", default="mysql")
parser.add_argument("--host-port", type=int, default=3306)
parser.add_argument("--database-user", choices=("arte_test_u", "arte_perf_p01"), default="arte_test_u")
parser.add_argument("--database-password-file", type=Path, default=Path("docs/performance/.local/mysql-password"))
parser.add_argument("--replace", action="store_true", help="Replace tables in the local performance database")
args = parser.parse_args()

private = Path("docs/performance/.local").resolve()
snapshot = args.snapshot.resolve()
if not snapshot.is_relative_to(private):
    parser.error("snapshot must be under docs/performance/.local")
manifest = json.loads((snapshot / "manifest.json").read_text())
counts = manifest["counts"]
if (manifest.get("targetSchema") != TARGET or not manifest.get("verifiedImport") or not counts
        or any(not IDENTIFIER.fullmatch(name) or DAILYWORK.search(name) for name in counts)):
    raise SystemExit("Unexpected snapshot manifest")
archive = snapshot / "snapshot.sql.gz"
with gzip.open(archive, "rb") as data:
    if hashlib.file_digest(data, "sha256").hexdigest() != manifest["snapshotSha256"]:
        raise SystemExit("Snapshot checksum does not match the verified manifest")
mapping = subprocess.check_output(["docker", "port", args.container, "3306/tcp"], text=True)
if mapping.strip() != f"127.0.0.1:{args.host_port}":
    raise SystemExit("Target container must publish MySQL on the specified loopback port")
env = dict(os.environ, MYSQL_PWD=args.database_password_file.read_text().rstrip("\r\n"))
cli = command(args.container, "mysql", "127.0.0.1", 3306, args.database_user, TARGET, "PREFERRED")
if sql(cli, env, "SELECT DATABASE()") != [TARGET]:
    raise SystemExit("Refusing to restore outside the performance schema")
current = [tuple(line.split("\t")) for line in sql(cli, env, INVENTORY)]
if current:
    if not args.replace:
        raise SystemExit("Target has tables. Stop the test backend and pass --replace to reset it.")
    if any(name not in counts or kind != "BASE TABLE" or engine != "InnoDB" for name, kind, engine in current):
        raise SystemExit("Target contains objects outside this snapshot")
    names = ", ".join(f"`{name}`" for name, _, _ in current)
    sql(cli, env, f"SET SESSION foreign_key_checks=0; DROP TABLE {names};")
with gzip.open(archive, "rb") as data, subprocess.Popen(cli, env=env, stdin=subprocess.PIPE) as restore:
    shutil.copyfileobj(data, restore.stdin)
    restore.stdin.close()
    if restore.wait():
        raise SystemExit("Restore failed. The local target may be partial.")
check = " UNION ALL ".join(f"SELECT '{name}', COUNT(*) FROM `{name}`" for name in counts)
actual = {name: int(count) for name, count in (row.split("\t") for row in sql(cli, env, check))}
if actual != counts:
    raise SystemExit("Restored table counts do not match the manifest")
print(f"Restored {TARGET}: {len(counts)} tables, {sum(counts.values())} rows, SHA256 {manifest['snapshotSha256']}")
