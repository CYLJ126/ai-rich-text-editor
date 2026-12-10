#!/usr/bin/env python3
"""Summarize local folder account-lock evidence without publishing raw traces."""

import argparse
from collections import Counter, defaultdict
import gzip
import json
from math import ceil
from pathlib import Path
import re

ACCOUNT_QUERY = "FROM arte_rbac_user WHERE id = ? FOR UPDATE"


def sample_trace(base):
    run = json.loads(base.with_suffix(".json").read_text())
    samples = {sample["traceId"]: sample["ms"] for sample in run["runs"]["empty"]["samples"]
               if sample["ok"] and not sample["warmup"]}
    queries = defaultdict(list)
    for path in Path(str(base) + ".logs").glob("sql*.log*"):
        with (gzip.open(path, "rt") if path.suffix == ".gz" else path.open()) as source:
            for line in source:
                try:
                    item = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if item.get("event") == "SQL_QUERY" and item.get("traceId") in samples:
                    queries[item["traceId"]].append(item)
    if not samples or set(queries) != set(samples):
        raise ValueError(f"Missing samples or SQL trace for {base.name}")
    rows = []
    for trace, elapsed in samples.items():
        statements = queries[trace]
        account = [row["executeMs"] for row in statements
                   if any(ACCOUNT_QUERY in entry["sql"] for entry in row.get("statements", []))]
        rows.append((elapsed, sum(account), len(statements)))
    rows.sort()
    http, account, count = rows[ceil(len(rows) * 0.95) - 1]
    return {"count": len(rows), "httpP95Ms": round(http, 2), "accountLockSqlAtHttpP95Ms": round(account, 2),
            "sqlCountAtHttpP95": count, "requestsWithAccountLockSql": sum(row[1] > 0 for row in rows)}


def sample_waits(path):
    locks = Counter()
    blockers = Counter()
    for line in path.read_text().splitlines():
        _, table, index, lock_type, requested, held, _, _, same, _, blocking_sql = line.split("\t")
        locks[table, index, lock_type, requested, held, same] += 1
        match = re.search(r"\bFROM\s+`?(arte_[a-z0-9_]+)`?", blocking_sql, re.I)
        if match:
            blockers[match[1].lower()] += 1
    return {"locks": [{"table": table, "index": index, "type": lock_type, "requestedMode": requested, "blockingMode": held,
                       "sameRecord": same == "1", "observations": count}
                      for (table, index, lock_type, requested, held, same), count in locks.most_common()],
            "blockerQueryTables": dict(blockers.most_common())}


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--trace", type=Path, action="append", default=[])
parser.add_argument("--waits", type=Path, action="append", default=[])
args = parser.parse_args()
print(json.dumps({"emptyDirectory": {f"{base.parent.name}/{base.name}": sample_trace(base) for base in args.trace},
                  "waits": {path.stem: sample_waits(path) for path in args.waits}}, indent=2))
