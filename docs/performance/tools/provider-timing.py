#!/usr/bin/env python3
"""Join article translation samples to model HTTP send events and optional SQL traces."""

import argparse
from collections import defaultdict
from datetime import datetime
import gzip
import json
import math
from pathlib import Path
import re
from zoneinfo import ZoneInfo

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("run", type=Path)
parser.add_argument("--info", type=Path, nargs="+", required=True, metavar="LOG",
                    help="Info logs in chronological order, including rotated archives")
parser.add_argument("--sql", type=Path, nargs="+", metavar="LOG")
args = parser.parse_args()

run = json.loads(args.run.read_text())
if not run["runs"]:
    parser.error("The scenario did not reach article translation")

admission = re.compile(r"^\[[^]]+\] \[[^]]+\] \[(\w+)\].*AI admission committed, invocationId=([\w-]+)")
timing = re.compile(r"^\[(\d\d:\d\d:\d\d\.\d+)\].*AI_TIMING invocationId=([\w-]+).* "
                    r"stage=(DISPATCH_START|GATEWAY_SUBSCRIBED|PROVIDER_REQUEST_SENT)\b")
worker = re.compile(r"ARTE_PERF_GENERATION_SQL invocationId=([\w-]+) sqlTraceId=(\w+)")
starts, invocations = {}, {}
stages, dispatch_traces = defaultdict(dict), defaultdict(list)
for path in args.info:
    opener = gzip.open(path, "rt") if path.suffix == ".gz" else path.open()
    with opener as lines:
        for line in lines:
            if "AI_HTTP_METRICS " in line:
                event = json.loads(line.split("AI_HTTP_METRICS ", 1)[1])
                starts[event["traceId"]] = event["mvcStartedEpochMs"]
            if row := admission.search(line):
                invocations[row[1]] = row[2]
            if row := timing.search(line):
                stages[row[2]].setdefault(row[3], datetime.strptime(row[1], "%H:%M:%S.%f"))
            if args.sql and (row := worker.search(line)):
                dispatch_traces[row[1]].append(row[2])

queries = defaultdict(list)
for path in args.sql or ():
    opener = gzip.open(path, "rt") if path.suffix == ".gz" else path.open()
    with opener as lines:
        for line in lines:
            event = json.loads(line)
            if event.get("event") == "SQL_QUERY" and event["traceId"]:
                queries[event["traceId"]].append(event)

day_ms = 24 * 60 * 60 * 1_000
zone = ZoneInfo("Asia/Shanghai")


def time_of_day_ms(value):
    return ((value.hour * 60 + value.minute) * 60 + value.second) * 1_000 + value.microsecond // 1_000


def elapsed_since(started, stage):
    local = datetime.fromtimestamp(started / 1_000, zone)
    return (time_of_day_ms(stage) - time_of_day_ms(local)) % day_ms


def p95(values):
    return sorted(values)[math.ceil(len(values) * 0.95) - 1]


for name, scene in run["runs"].items():
    prepare = None
    times, worker_times, gateway_times, insertion_times = [], [], [], []
    submit_sql, prepare_sql, worker_sql = [], [], []
    elapsed = None
    for sample in scene["samples"]:
        if sample["warmup"]:
            continue
        if not sample["ok"]:
            parser.error(f"{name}: {sample['step']} failed")
        if sample["step"] == "article/ai/prepare":
            prepare = sample["traceId"]
            elapsed = sample["ms"]
        elif elapsed is not None:
            elapsed += sample["ms"]
            if sample["step"] == "article/ai/adopt":
                insertion_times.append(round(elapsed, 2))
                elapsed = None
        if sample["step"] == "article/ai/submit":
            submit = sample["traceId"]
            invocation = invocations.get(submit)
            events = stages.get(invocation, {})
            if prepare not in starts or "PROVIDER_REQUEST_SENT" not in events:
                parser.error(f"{name}: failed to pair a prepare with an HTTP send")
            started = starts[prepare]
            to_send = elapsed_since(started, events["PROVIDER_REQUEST_SENT"])
            times.append(to_send)
            dispatch = events.get("DISPATCH_START")
            if dispatch:
                worker_times.append(to_send - elapsed_since(started, dispatch))
            gateway = events.get("GATEWAY_SUBSCRIBED")
            if gateway:
                gateway_times.append(to_send - elapsed_since(started, gateway))
            if args.sql:
                traces = dispatch_traces[invocation]
                if len(traces) != 1 or not dispatch:
                    parser.error(f"{name}: expected exactly one traced worker dispatch")
                # Info events have millisecond precision. Include SQL started within the send timestamp.
                cutoff = started + to_send + 1
                before_send = [query for query in queries[traces[0]]
                               if datetime.fromisoformat(query["startedAt"]).timestamp() * 1_000 < cutoff]
                if not all((queries[prepare], queries[submit], before_send)):
                    parser.error(f"{name}: missing prepare, submit or worker SQL events")
                prepare_sql.append(sum(query["statementCount"] for query in queries[prepare]))
                submit_sql.append(sum(query["statementCount"] for query in queries[submit]))
                worker_sql.append(sum(query["statementCount"] for query in before_send))
            prepare = None
    if len(times) != run["count"]:
        parser.error(f"{name}: expected {run['count']} HTTP sends, found {len(times)}")
    report = {"scene": name, "samplesMs": times, "p95Ms": p95(times)}
    if len(worker_times) == len(times):
        report.update(workerToSendMs=worker_times, workerToSendP95Ms=p95(worker_times))
    if len(gateway_times) == len(times):
        report.update(gatewayToSendMs=gateway_times, gatewayToSendP95Ms=p95(gateway_times))
    if len(insertion_times) == len(times):
        report.update(prepareThroughAdoptMs=insertion_times, prepareThroughAdoptP95Ms=p95(insertion_times))
    if args.sql:
        report.update(prepareSql=prepare_sql, submitSql=submit_sql, workerBeforeSendSql=worker_sql)
    print(json.dumps(report))
