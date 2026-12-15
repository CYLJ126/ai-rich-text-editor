"""Compare recorded article-chat preflights and blinded answer judgments."""

import argparse
import json
import re
from collections import Counter
from pathlib import Path
from statistics import mean, median


KS = (5, 10, 20)


def read(path):
    return json.loads(path.read_text())


def reference_id(ref):
    return (ref["resourceId"], ref["version"], ref["rangeRef"], ref["contentDigest"])


def coverage(points, evidence):
    if not points:
        return None
    return sum(any(set(alternative) <= evidence for alternative in alternatives)
               for alternatives in points) / len(points)


def summarize(rows):
    latency = sorted(row["preflightMs"] for row in rows if "preflightMs" in row)
    metrics = {
        field: mean(values) if (values := [r[field] for r in rows if r.get(field) is not None]) else None
        for field in ("rankedCoverage", "rankedComplete", "includedCoverage", "includedComplete",
                      "answerCoverage", "citationSupport", "inputTokens")
    }
    return {
        "counts": dict(Counter(row["state"] for row in rows)),
        "metrics": metrics,
        "preflightP50Ms": median(latency) if latency else None,
        "preflightP95Ms": latency[(95 * len(latency) - 1) // 100] if latency else None,
    }


def compare(fixtures, directory):
    report = []
    for item in fixtures["cases"]:
        case_id = item["id"]
        if not re.fullmatch(r"[A-Za-z0-9_-]+", case_id):
            raise ValueError("Invalid fixture case ID")
        seed_file = directory / f"{case_id}-candidates.json"
        seed = read(seed_file)["plan"]["materials"]["resolved"] if seed_file.is_file() else None
        required = item.get("proofs", [])
        for k in KS:
            file = directory / f"{case_id}-top{k}.json"
            row = {"id": case_id, "group": item["group"], "k": k, "state": "MISSING"}
            report.append(row)
            if seed is None or not file.is_file():
                continue
            capture = read(file)
            plan = capture.get("plan")
            if not plan:
                row["state"] = "PREFLIGHT_FAILED"
                continue
            materials = plan["materials"]
            expected = [reference_id(ref) for ref in seed[:k]]
            actual = [reference_id(ref) for ref in materials["resolved"]]
            if actual != expected:
                row["state"] = "CANDIDATE_MISMATCH"
                continue
            admitted = {reference_id(source["resource"]) for source in materials["included"]}
            if not admitted <= set(actual):
                row["state"] = "SCOPE_MISMATCH"
                continue
            listed = coverage(required, {ref[2] for ref in actual})
            included = coverage(required, {ref[2] for ref in admitted})
            judgment = item.get("judgments", {}).get(str(k), {}) if capture.get("answer") else {}
            status = capture.get("status") or capture.get("receipt") or {}
            row.update(state=status.get("state", "PREFLIGHT"),
                       rankedCoverage=listed, rankedComplete=listed == 1 if listed is not None else None,
                       includedCoverage=included, includedComplete=included == 1 if included is not None else None,
                       answerCoverage=judgment.get("answerCoverage"), citationSupport=judgment.get("citationSupport"),
                       inputTokens=plan["inputTokens"], preflightMs=capture["preflightMs"])
    return report


def paired(before, after, metric):
    left = {r["id"]: r[metric] for r in before if r.get(metric) is not None}
    right = {r["id"]: r[metric] for r in after if r.get(metric) is not None}
    common = left.keys() & right.keys()
    result = Counter("gain" if right[i] > left[i] else "loss" if right[i] < left[i] else "same" for i in common)
    return {"paired": len(common), **{key: result[key] for key in ("gain", "loss", "same")}}


def compare_baseline(rows, baseline):
    result = {}
    for k in KS:
        current = [r for r in rows if r["k"] == k]
        previous = [r for r in baseline if r["k"] == k]
        result[k] = {metric: paired(previous, current, metric)
                     for metric in ("rankedCoverage", "includedCoverage", "answerCoverage")}
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("capture_dir", type=Path)
    parser.add_argument("--baseline", type=Path, help="Report from the same frozen fixture and scope")
    args = parser.parse_args()
    fixtures = read(args.fixture)
    rows = compare(fixtures, args.capture_dir)
    by_group = {}
    for group in sorted({r["group"] for r in rows}):
        by_group[group] = {k: summarize([r for r in rows if r["k"] == k and r["group"] == group]) for k in KS}
    by_k = {k: [r for r in rows if r["k"] == k] for k in KS}
    pairs = {f"{a}-{b}": {m: paired(by_k[a], by_k[b], m) for m in ("rankedCoverage", "includedCoverage", "answerCoverage")}
             for a, b in zip(KS, KS[1:])}
    report = {"version": fixtures["version"], "groups": by_group, "pairs": pairs, "rows": rows}
    if args.baseline:
        baseline = read(args.baseline)
        if baseline["version"] != fixtures["version"]:
            parser.error("Baseline requires the same frozen fixture version")
        report["baselinePairs"] = compare_baseline(rows, baseline["rows"])
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
