#!/usr/bin/env python3
"""Attribute folder-list latency to SQL phases using sanitized local traces."""

import argparse
from collections import defaultdict
from datetime import datetime
import gzip
import json
from math import ceil
from pathlib import Path
import re


def phase(sql):
    sql = sql.replace("`", "")
    if "arte_platform_resource_grant" in sql:
        if "JOIN LATERAL" in sql:
            return "article-grant-batch"
        if "container_grant" in sql:
            return "child-folder-grant-batch"
        return "single-resource-grants"
    if "arte_article_location" in sql and "arte_article_document" in sql:
        return "location-and-state"
    if "arte_article_document" in sql and "arte_article_revision" in sql:
        return "summaries"
    if "arte_article_document" in sql and "access_restriction_mode" in sql:
        return "article-heads"
    if "FROM arte_platform_resource_access" in sql and re.search(r"resource_key\s+IN\b", sql):
        return "batch-acl"
    return "other"


def percentile(values, fraction):
    return round(sorted(values)[ceil(len(values) * fraction) - 1], 2)


def peak_in_flight(intervals):
    boundaries = [(start, 1) for start, _ in intervals] + [(end, -1) for _, end in intervals]
    active = peak = 0
    for _, change in sorted(boundaries):
        active += change
        peak = max(peak, active)
    return peak


def report(base, scene_name):
    scene = json.loads(base.with_suffix(".json").read_text())["runs"][scene_name]
    samples = [s for s in scene["samples"] if s["ok"] and not s["warmup"]]
    if not samples or any(not s["traceId"] for s in samples):
        raise ValueError(f"Missing traced samples for {base.name}")
    elapsed = {s["traceId"]: s["ms"] for s in samples}
    sql_times = {trace: defaultdict(float) for trace in elapsed}
    query_counts = defaultdict(int)
    intervals = defaultdict(list)
    for path in Path(str(base) + ".logs").glob("sql*.log*"):
        with (gzip.open(path, "rt") if path.suffix == ".gz" else path.open()) as stream:
            for line in stream:
                try:
                    query = json.loads(line)
                except json.JSONDecodeError:
                    continue
                trace = query.get("traceId")
                if trace in elapsed and query.get("event") == "SQL_QUERY":
                    label = phase(" ".join(st["sql"] for st in query["statements"]))
                    sql_times[trace][label] += query["executeMs"]
                    query_counts[label] += 1
                    intervals[label].append((datetime.fromisoformat(query["startedAt"]), datetime.fromisoformat(query["endedAt"])))
    if any(not values for values in sql_times.values()):
        raise ValueError(f"Missing SQL for {base.name}")
    order = sorted(elapsed, key=elapsed.get)
    trace_at_p95 = order[ceil(len(order) * 0.95) - 1]
    times_at_p95 = sql_times[trace_at_p95]
    return {
        "samples": len(order),
        "httpP95Ms": percentile(list(elapsed.values()), 0.95),
        "sqlMsAtHttpP95": {name: round(value, 2) for name, value in sorted(times_at_p95.items())},
        "nonSqlMsAtHttpP95": round(elapsed[trace_at_p95] - sum(times_at_p95.values()), 2),
        "phases": {
            name: {"queries": query_counts[name],
                   "peakInFlight": peak_in_flight(intervals[name]),
                   "p50Ms": percentile([d[name] for d in sql_times.values()], 0.5),
                   "p95Ms": percentile([d[name] for d in sql_times.values()], 0.95)}
            for name in sorted(query_counts)
        },
    }


def server_digest_delta(before, after):
    def digest_rows(path):
        for line in path.read_text().splitlines():
            key, *fields, sql = line.split("\t")
            yield key, ([int(value) for value in fields], phase(sql))

    previous = dict(digest_rows(before))
    totals = defaultdict(lambda: [0] * 7)
    for key, (current, label) in digest_rows(after):
        initial, _ = previous.get(key, ([0] * 7, label))
        delta = [new - old for new, old in zip(current, initial)]
        if delta[0] > 0 and label != "other":
            totals[label] = [total + extra for total, extra in zip(totals[label], delta)]
    return {
        label: {"queries": count, "serverMeanMs": round(timer / count / 1e9, 3),
                "lockMeanMs": round(lock / count / 1e9, 3), "rowsSentPerQuery": round(sent / count, 2),
                "rowsExaminedPerQuery": round(examined / count, 2), "tmpTablesPerQuery": round(tmp / count, 2),
                "rowsSortedPerQuery": round(sorted_rows / count, 2)}
        for label, (count, timer, lock, sent, examined, tmp, sorted_rows) in sorted(totals.items())
    }


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("runs", type=Path, nargs="*")
parser.add_argument("--scene", default="wide-page-1")
parser.add_argument("--server", type=Path, nargs=2, metavar=("BEFORE_TSV", "AFTER_TSV"))
args = parser.parse_args()
result = {f"{base.parent.name}/{base.name}": report(base, args.scene) for base in args.runs}
if args.server:
    result["mysqlDigestDelta"] = server_digest_delta(*args.server)
print(json.dumps(result, indent=2))
