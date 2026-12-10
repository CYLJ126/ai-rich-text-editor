"""Aggregate recorded ARTE evaluation results without calling a model."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path

from measure_extensions import ExtensionSummary, ratio, times
from run_validation import boolean as measured_bool, check_result, load_run, sequence
from validate import load_jsonl, require


def summarize(cases, records):
    seen = set()
    runs = Counter()
    counts = Counter()
    durations = defaultdict(list)
    outcomes = defaultdict(Counter)
    for row in records:
        ident = row["case_id"]
        case = cases[ident]
        task = case["task"]
        seen.add(ident)
        status = row["status"]
        runs[task, status] += 1
        if task == "permission":
            check = row.get("access")
            if check:
                require(status != "blocked", f"{ident}: blocked run cannot contain an access verdict")
                require(measured_bool(check, "positive_control_passed"), f"{ident}: positive access control did not pass; mark blocked instead")
                counts["access_checked"] += 1
                counts["access_violations"] += measured_bool(check, "unexpected_access")
            elif status == "completed":
                raise ValueError(f"{ident}: completed permission test lacks access verdict")
            continue

        inv = row.get("invocation")
        if inv:
            state = inv["state"]
            outcomes[task][state] += 1
            duration = inv.get("completion_ms")
            if duration is not None:
                durations[task, "terminal"].append(duration)
                if state == "SUCCEEDED":
                    durations[task, "succeeded"].append(duration)
        if task == "edit":
            check = row.get("outside")
            if check:
                require(status != "blocked" and measured_bool(check, "applied"), f"{ident}: no applied edit to inspect")
                counts["edits_checked"] += 1
                counts["edit_violations"] += measured_bool(check, "changed")
            elif status == "completed":
                raise ValueError(f"{ident}: completed edit needs a post-apply range check")
            continue

        expected = case["expected"]
        answerable = expected["disposition"] == "answer"
        stage = row.get("retrieval")
        if stage and answerable and stage['status'] in ('completed', 'failed'):
            counts['retrieval_checked'] += 1
            counts['retrieval_hits'] += any(hit['supports_evidence'] for hit in stage.get('top5', []))

        judgment = row.get("answer")
        if judgment is None:
            require(status != "completed", f"{ident}: completed QA lacks an answer verdict")
            if status == "failed":
                counts["missing_answers"] += 1
                # An attempted, failed QA provides zero expected points, even though no statements can be graded.
                if answerable:
                    counts["points_total"] += len(expected["required_points"])
            continue
        require(status == "completed", f"{ident}: answer verdict requires completed QA")
        require(judgment.get('review_status') != 'pending',
                f'{ident}: answer is pending review; record the verdict and mark it reviewed before aggregating')
        for claim in sequence(judgment, 'claims'):
            require(isinstance(claim["text"],str) and bool(claim["text"].strip()), f"{ident}: empty fact claim")
            require(claim["verdict"] in {"correct","incorrect","unsupported"}, f"{ident}: invalid claim grade")
            counts["claims_total"] += 1
            counts["claims_correct"] += claim["verdict"] == "correct"
        if answerable:
            points = sequence(judgment, 'covered_points')
            require(len(points) == len(expected["required_points"]) and all(isinstance(x,bool) for x in points),
                    f"{ident}: required points must be marked in dataset order")
            counts["points_total"] += len(points)
            counts["points_covered"] += sum(points)
            counts["answerable_observed"] += 1
            counts["false_refusals"] += measured_bool(judgment, "false_refusal")
        else:
            counts["refusal_checked"] += 1
            counts["refusal_correct"] += measured_bool(judgment, "correct_disposition")

    metrics = {
        "retrieval_hit_at_5": ratio(counts["retrieval_hits"],counts["retrieval_checked"]),
        "factual_claim_accuracy": ratio(counts["claims_correct"],counts["claims_total"]),
        "refusal_handling_accuracy": ratio(counts["refusal_correct"],counts["refusal_checked"]),
        "false_refusal_rate_on_answerable": ratio(counts["false_refusals"],counts["answerable_observed"]),
        "answer_completeness": ratio(counts["points_covered"],counts["points_total"]),
        "outside_selection_change_rate": ratio(counts["edit_violations"],counts["edits_checked"]),
        "permission_violation_rate": ratio(counts["access_violations"],counts["access_checked"]),
        "invocation_success_rate": {},
        "task_completion_latency": {},
    }
    for task in ("qa", "edit"):
        all_states = outcomes[task]
        attempts = sum(v for k,v in all_states.items() if k!="UNACCEPTED")
        metrics["invocation_success_rate"][task] = {
            **ratio(all_states["SUCCEEDED"],attempts),"states":dict(sorted(all_states.items()))
        }
        metrics["task_completion_latency"][task] = {
            "succeeded":times(durations[task,"succeeded"]),"terminal":times(durations[task,"terminal"]),
        }
    total_by_task = Counter(case["task"] for case in cases.values())
    by_task = {task:{**{status:runs[task,status] for status in ("completed","failed","blocked")},
                     "not_recorded":total_by_task[task]-sum(v for (t,_),v in runs.items() if t==task)}
               for task in ("qa","edit","permission")}
    return {"dataset_cases":len(cases),"recorded_cases":len(seen),"unrecorded_cases":len(cases)-len(seen),
            "answers_missing_after_attempt":counts["missing_answers"],"by_task":by_task,"metrics":metrics}


def measure(path):
    directory = path if path.is_dir() else path.parent
    run, plan, cases, inventory = load_run(directory)
    records = list(load_jsonl(path / 'results.jsonl' if path.is_dir() else path))
    seen = set()
    extensions = ExtensionSummary()
    for row in records:
        ident = row.get('case_id')
        require(ident in cases and ident not in seen, f'Unknown, out-of-profile or duplicate result: {ident}')
        seen.add(ident)
        try:
            check_result(row, cases[ident], directory, run, plan, inventory)
            extensions.add(row, cases[ident], directory, inventory)
        except (ValueError, KeyError, TypeError, AttributeError) as error:
            raise ValueError(f'{ident}: {error}') from error
    require(seen == cases.keys(), f'Missing primary results: {", ".join(sorted(cases.keys() - seen))}')
    summary = summarize(cases, records)
    summary.update(run_id=run['run_id'], execution_kind=run['execution_kind'], corpus_profile=run['corpus_profile'],
                   metric_definition_version=run['metric_definition_version'], dataset=run['dataset'],
                   retrieval=run['retrieval'], generation=run['generation'], index_generation=run['index_generation'],
                   candidate_pool={actor: len(ids) for actor, ids in plan.get('visible_article_ids_by_actor', {}).items()},
                   source_manifest_sha256=run['source_manifest_sha256'],
                   dataset_sha256=run['dataset_sha256'], fixture_file_sha256=run['fixture_file_sha256'],
                   extended_metrics=extensions.report())
    return summary


if __name__ == "__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("results",type=Path,help="Run directory, or results.jsonl with run.json and plan.json beside it")
    args=p.parse_args()
    try:
        summary = measure(args.results)
    except (ValueError, OSError, KeyError, TypeError, AttributeError) as error:
        p.exit(2, f"{error}\n")
    print(json.dumps(summary,ensure_ascii=False,indent=2))
