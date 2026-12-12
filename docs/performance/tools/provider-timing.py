#!/usr/bin/env python3
"""Join serial article benchmark samples to model HTTP send events."""

import argparse
from datetime import datetime
import json
import math
from pathlib import Path
import re
from zoneinfo import ZoneInfo

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("run", type=Path)
parser.add_argument("--info", type=Path, required=True)
args = parser.parse_args()

run = json.loads(args.run.read_text())
if run["concurrency"] != 1:
    parser.error("The prepare and submit samples must be serial")
if not run["runs"]:
    parser.error("The scenario did not reach article translation")

admission = re.compile(r"^\[[^]]+\] \[[^]]+\] \[(\w+)\].*AI admission committed, invocationId=([\w-]+)")
sent = re.compile(r"^\[(\d\d:\d\d:\d\d\.\d+)\].*AI_TIMING invocationId=([\w-]+).* stage=PROVIDER_REQUEST_SENT\b")
starts, invocations, sends = {}, {}, {}
with args.info.open() as lines:
    for line in lines:
        if "AI_HTTP_METRICS " in line:
            event = json.loads(line.split("AI_HTTP_METRICS ", 1)[1])
            starts[event["traceId"]] = event["mvcStartedEpochMs"]
        if row := admission.search(line):
            invocations[row[1]] = row[2]
        if row := sent.search(line):
            sends.setdefault(row[2], datetime.strptime(row[1], "%H:%M:%S.%f"))

day_ms = 24 * 60 * 60 * 1_000
zone = ZoneInfo("Asia/Shanghai")


def time_of_day_ms(value):
    return ((value.hour * 60 + value.minute) * 60 + value.second) * 1_000 + value.microsecond // 1_000


for name, scene in run["runs"].items():
    prepare = None
    times = []
    for sample in scene["samples"]:
        if sample["warmup"]:
            continue
        if not sample["ok"]:
            parser.error(f"{name}: {sample['step']} failed")
        if sample["step"] == "article/ai/prepare":
            prepare = sample["traceId"]
        if sample["step"] == "article/ai/submit":
            invocation = invocations.get(sample["traceId"])
            if prepare not in starts or invocation not in sends:
                parser.error(f"{name}: failed to pair a prepare with an HTTP send")
            started = datetime.fromtimestamp(starts[prepare] / 1_000, zone)
            times.append((time_of_day_ms(sends[invocation]) - time_of_day_ms(started)) % day_ms)
            prepare = None
    if len(times) != run["count"]:
        parser.error(f"{name}: expected {run['count']} HTTP sends, found {len(times)}")
    print(json.dumps({"scene": name, "samplesMs": times, "p95Ms": sorted(times)[math.ceil(len(times) * 0.95) - 1]}))
