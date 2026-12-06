"""Export only the evaluation source corpus from a loopback MySQL connection."""
import argparse
import getpass
import json
import os
from pathlib import Path

from validate import ROOT, load_frozen_manifest, validate_inventory


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--user", default="arte_test_u")
    parser.add_argument("--database", default="arte_test_set", help="Loopback schema restored for this evaluation")
    parser.add_argument("--port", type=int, default=3306)
    parser.add_argument("--output", type=Path, default=ROOT / "snapshots" / "source-v1.json")
    args = parser.parse_args()
    try:
        manifest = validate_inventory(load_frozen_manifest())
    except ValueError as error:
        parser.exit(2, f"{error}\n")
    try:
        from pymysql import connect
        from pymysql.cursors import DictCursor
    except ImportError:
        parser.exit(2, "Install PyMySQL in a local virtual environment to export a snapshot.\n")

    wanted = tuple(row["article_id"] for row in manifest.values())
    parameters = ",".join(["%s"] * len(wanted))
    password = getpass.getpass("Local evaluation database password: ")
    with connect(host="127.0.0.1", port=args.port, user=args.user, password=password, database=args.database,
                 charset="utf8mb4", connect_timeout=8, read_timeout=30, cursorclass=DictCursor) as db, db.cursor() as cur:
        cur.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
        cur.execute(f"""SELECT d.id,d.title,d.current_revision AS revision,d.version,d.tenant_id,d.workspace_id,
                               r.document_schema,r.content_digest,r.canonical_json
                        FROM arte_article_document d JOIN arte_article_revision r
                        ON r.article_id=d.id AND r.tenant_id=d.tenant_id AND r.workspace_id=d.workspace_id
                        AND r.revision_no=d.current_revision WHERE d.state='ACTIVE' AND d.id IN ({parameters})""", wanted)
        articles = cur.fetchall()

    if len(articles) != len(wanted):
        parser.exit(2, f"Expected {len(wanted)} active articles, found {len(articles)}.\n")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with os.fdopen(os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as output:
        json.dump({"articles": articles}, output, ensure_ascii=False)
        output.write("\n")
    print(f"Saved {len(articles)} frozen retrieval articles to {args.output}")


if __name__ == "__main__":
    main()
