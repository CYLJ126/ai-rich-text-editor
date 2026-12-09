#!/usr/bin/env python3
"""Set a temporary password for an existing account in the local copy only."""
import argparse
import os
from pathlib import Path
import re
import secrets
import subprocess

from snapshot import TARGET, command, sql

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("account")
parser.add_argument("--container", default="mysql")
parser.add_argument("--host-port", type=int, default=3306)
parser.add_argument("--output", type=Path, default=Path("docs/performance/.local/login-password"))
parser.add_argument("--database-user", choices=("arte_test_u", "arte_perf_p01"), default="arte_test_u")
parser.add_argument("--database-password-file", type=Path, default=Path("docs/performance/.local/mysql-password"))
args = parser.parse_args()
if not re.fullmatch(r"[a-zA-Z0-9_.-]{1,64}", args.account):
    parser.error("invalid application account name")
os.umask(0o077)
output = args.output.resolve()
if not output.is_relative_to(Path("docs/performance/.local").resolve()):
    parser.error("output must be under docs/performance/.local")
if output.exists():
    parser.error("archive or remove the previous local login-password file before rotating it")
mapping = subprocess.check_output(["docker", "port", args.container, "3306/tcp"], text=True)
if mapping.strip() != f"127.0.0.1:{args.host_port}":
    parser.error("expected the local MySQL container to expose the specified loopback port")
env = dict(os.environ, MYSQL_PWD=args.database_password_file.read_text().rstrip("\r\n"))
cli = command(args.container, "mysql", "127.0.0.1", 3306, args.database_user, TARGET, "PREFERRED")
if sql(cli, env, "SELECT DATABASE()") != [TARGET]:
    raise SystemExit("Refusing to modify an account outside the performance schema")
password = secrets.token_hex(24)
hashed = subprocess.check_output(
    ["htpasswd", "-niBC", "10", "fixture"], input=password + "\n", text=True
).strip().split(":", 1)[1]
if not re.fullmatch(r"\$2[aby]\$10\$[./a-zA-Z0-9]{53}", hashed):
    raise SystemExit("Unexpected bcrypt password format")
# Pass the password hash through stdin, keeping it out of the process command line.
updated = subprocess.check_output(
    cli + ["--batch", "--skip-column-names"], env=env, text=True,
    input=(f"UPDATE {TARGET}.arte_rbac_user SET password='{hashed}' "
           f"WHERE user_name='{args.account}' AND status='1'; SELECT ROW_COUNT();"),
).strip()
if updated != "1":
    raise SystemExit("Expected one active local account")
with output.open("x") as handle:
    handle.write(password + "\n")
print("Local application login fixture prepared")
