#!/usr/bin/env python3
"""Join benchmark samples with application SQL and HTTP logs and emit aggregate JSON."""
import argparse
import collections
import gzip
import json
import math
from pathlib import Path


def p95(values):
    if not values:
        return None
    values = sorted(values)
    return round(values[math.ceil(len(values) * 0.95) - 1], 2)


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("run", type=Path)
parser.add_argument("--sql", type=Path, nargs="+", required=True)
parser.add_argument("--http", type=Path, required=True)
args = parser.parse_args()

run = json.loads(args.run.read_text())
samples = [s for scene in run["runs"].values() for s in scene["samples"] if s["ok"] and not s["warmup"]]
traces = {s["traceId"] for s in samples if s["traceId"]}
query_counts = collections.Counter()
query_times = collections.Counter()
connections = {}
auth = {}
server_first_write = {}
for path in args.sql:
    with (gzip.open(path, "rt") if path.suffix == ".gz" else path.open()) as lines:
        for line in lines:
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            key = row.get("traceId")
            if key in traces and row.get("event") == "SQL_QUERY":
                query_counts[key] += 1
                query_times[key] += row["executeMs"]
with args.http.open() as lines:
    for line in lines:
        if "AI_HTTP_METRICS " not in line:
            continue
        try:
            row = json.loads(line.split("AI_HTTP_METRICS ", 1)[1])
        except json.JSONDecodeError:
            continue
        if row["traceId"] in traces:
            if row.get("serverFirstWriteMs") is not None:
                server_first_write[row["traceId"]] = row["serverFirstWriteMs"]
            if row.get("connectionCount", 0) > 0:
                connections[row["traceId"]] = row["connectionAcquireMs"]
            if row.get("initialAuthorizationCount", 0) > 0:
                auth[row["traceId"]] = row["initialAuthorizationMs"]

report = {}
for name, scene in run["runs"].items():
    summary = scene.get("summary")
    if summary is None:
        failures = [s for s in scene["samples"] if not s["ok"]]
        report[name] = {"failure": [{k: s[k] for k in ("step", "status", "code", "error") if k in s}
                                    for s in failures]}
        continue
    rows = report[name] = {}
    for step, result in summary.items():
        step_traces = [s["traceId"] for s in scene["samples"] if s["ok"] and not s["warmup"] and s["step"] == step]
        rows[step] = {key: round(value, 2) if isinstance(value, float) else value for key, value in result.items()}
        failed_samples = [s for s in scene["samples"] if not s["warmup"] and not s["ok"] and s["step"] == step]
        failures = collections.Counter(
            f"{s.get('status', 'client')}:{s.get('terminalCode') or s.get('observed') or s.get('code', s.get('error'))}"
            for s in failed_samples
        )
        if failures:
            rows[step]["failures"] = failures
        terminal_samples = [s for s in failed_samples if "terminalCode" in s]
        if terminal_samples:
            rows[step]["terminalFailures"] = {
                "count": len(terminal_samples),
                "states": collections.Counter(s["observed"] for s in terminal_samples),
                "waitMsP95": p95([s["ms"] for s in terminal_samples]),
                "withoutActiveAttempt": sum(s["hasAttempt"] is False for s in terminal_samples),
                "withoutResult": sum(s["resultAvailable"] is False for s in terminal_samples),
            }
        rows[step]["skipped"] = run["count"] - result["valid"] - result["errors"]
        keys = [key for key in step_traces if key in query_counts]
        rows[step].update(
            serverFirstWriteMsP95=p95([server_first_write[key] for key in step_traces if key in server_first_write]),
            sqlSamples=len(keys),
            sqlCountP95=p95([query_counts[key] for key in keys]),
            sqlSumMsP95=p95([query_times[key] for key in keys]),
            acquireSumMsP95=p95([connections[key] for key in step_traces if key in connections]),
            initialAuthorizationMsP95=p95([auth[key] for key in step_traces if key in auth]),
        )
print(json.dumps({"count": run["count"], "concurrency": run["concurrency"], "scenarios": report}, indent=2))
