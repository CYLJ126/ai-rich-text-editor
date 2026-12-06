"""Initialize a fresh rehearsal database from the deploy manifest."""
import argparse
import getpass
import re
from pathlib import Path

import pymysql
import sqlparse

ROOT = Path(__file__).resolve().parent.parent
MANIFEST = ROOT / "deploy/mysql/sql/arte-current-schema.sql"


def scripts():
    statements = []
    for line in MANIFEST.read_text().splitlines():
        include = re.fullmatch(r"SOURCE /arte-schema/(app|ai|article)/([\w.-]+\.sql);", line)
        if include:
            if statements:
                yield MANIFEST.name, "\n".join(statements)
                statements.clear()
            module, name = include.groups()
            yield name, (ROOT / f"backend/arte-{module}/scripts" / name).read_text()
        elif line.strip().upper().startswith("SOURCE"):
            raise ValueError("Unrecognized deploy manifest include")
        else:
            statements.append(line)
    if statements:
        yield MANIFEST.name, "\n".join(statements)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True)
    parser.add_argument("--port", required=True, type=int)
    parser.add_argument("--database", required=True)
    parser.add_argument("--user", required=True)
    args = parser.parse_args()
    password = getpass.getpass("Target database password: ")
    with pymysql.connect(host=args.host, port=args.port, database=args.database, user=args.user,
                         password=password, charset="utf8mb4", autocommit=True, connect_timeout=10,
                         read_timeout=45) as conn, conn.cursor() as cur:
        cur.execute("SELECT DATABASE(), COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()")
        actual, count = cur.fetchone()
        if actual != args.database or count:
            raise SystemExit(f"Expected an empty {args.database!r} database, found {count} objects.")
        for name, sql in scripts():
            if re.search(r"^(?:DELIMITER|SOURCE|USE)\s", sql, re.I | re.M):
                raise SystemExit(f"{name}: use the deploy MySQL client initialization entry point.")
            for i, statement in enumerate(sqlparse.split(sql), 1):
                if not sqlparse.format(statement, strip_comments=True).strip().strip(";"):
                    continue
                try:
                    cur.execute(statement)
                    while cur.nextset():
                        pass
                except pymysql.MySQLError as error:
                    raise SystemExit(f"{name}, statement {i}: MySQL {error.args[0]} {error.args[1]}") from None
            print(f"Applied {name}", flush=True)
        cur.execute("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()")
        print(f"Initialized {actual}: {cur.fetchone()[0]} tables.", flush=True)


if __name__ == "__main__":
    main()
