"""Generate and verify six simulated runs locally. No network or model access."""
import argparse
from copy import deepcopy
from datetime import datetime, timezone
import json
from pathlib import Path
import subprocess
import sys

from measure import measure
from run_plan import PROFILES, RETRIEVAL_PROFILES, json_write, plan_for, prepare
from validate import ROOT, require, validate, value_at


def write_rows(path, rows):
    path.write_text(''.join(json.dumps(row, ensure_ascii=False) + '\n' for row in rows), encoding='utf-8')


def marked(ref, **fields):
    return {'status': 'measured', 'evidence_ref': ref, **fields}


def interval(reached, offset=0):
    return {'started_ms': 1000 + offset, 'last_checked_ms': 1300 + offset,
            'observed_ms': 1200 + offset if reached else None, 'poll_interval_ms': 50,
            'consecutive_confirmations': 3}


def edit_evidence(directory, record, case, inventory, snapshot):
    ident = case['id']
    selection = case['input']['selection']
    article = inventory[case['input']['article_ref']]
    before = deepcopy(snapshot[article['article_id']])
    paragraph = value_at(before, selection['pointer'])
    new_id = 'simulation-copy-' + ident
    paragraph['attrs']['nodeId'] = new_id
    (single,) = paragraph['content']
    source = single['text'].encode('utf-16-le')
    start, end = (2 * selection[key] for key in ('from_utf16', 'to_utf16'))
    single['text'] = (source[:start] + selection['expected_input'].encode('utf-16-le') + source[end:]).decode('utf-16-le')
    after = deepcopy(before)
    paragraph = value_at(after, selection['pointer'])
    source = paragraph['content'][0]['text'].encode('utf-16-le')
    replacement = case['expected']['reference_answer'].encode('utf-16-le')
    paragraph['content'][0]['text'] = (source[:start] + replacement + source[2 * selection['run_to_utf16']:]).decode('utf-16-le')
    if ident == 'ED-002':
        paragraph['attrs']['textAlign'] = 'center'
    before_path = Path('evidence') / f'{ident}-before.json'
    after_path = Path('evidence') / f'{ident}-after.json'
    json_write(directory / before_path, before)
    json_write(directory / after_path, after)
    comparison = subprocess.run([sys.executable, str(ROOT / 'verify-edit.py'), ident, str(directory / before_path),
                                 str(directory / after_path), '--copy-node-id', new_id], capture_output=True, text=True, check=True)
    verdict = json.loads(comparison.stdout)
    record['outside'] = {**verdict, 'before_ref': str(before_path), 'after_ref': str(after_path)}
    return not verdict['changed']


def retrieval_sample(case, inventory, plan, evidence_ref):
    grouped = {}
    for index, anchor in enumerate(case['evidence'], 1):
        source = inventory[anchor['article_ref']]
        placement = grouped.setdefault((source['ref'], anchor['node_id']), {
            'article_ref': source['ref'], 'article_id': source['article_id'], 'revision_no': source['revision_no'],
            'node_id': anchor['node_id'], 'excerpt': anchor['quote'], 'kind': 'passage', 'supports_evidence': [],
        })
        placement['supports_evidence'].append(index)
    candidates = list(grouped.values())[:5]
    if plan['profile'] == 'mixed-v1' and len(candidates) < 5:
        allowed = plan['visible_article_ids_by_actor'][case['input']['actor']]
        distractor = next(article for article in inventory.values() if article['ref'].startswith('D-') and article['article_id'] in allowed)
        candidates.insert(0, {'article_ref': distractor['ref'], 'article_id': distractor['article_id'],
                              'revision_no': distractor['revision_no'], 'title': distractor['title'],
                              'kind': 'title', 'supports_evidence': []})
    return {'status': 'completed', 'mode': 'INDEXED', 'observation': 'rag_ranker', 'request_ref': evidence_ref,
            'scan_limited': False, 'exhausted': len(candidates) < 5,
            'top5': [dict(item, rank=rank) for rank, item in enumerate(candidates, 1)]}


def sample(directory, case, inventory, plan, snapshot):
    ident, task = case['id'], case['task']
    profile = plan['profile']
    log = f'evidence/{ident}.json'
    result = {'case_id': ident, 'status': 'completed', 'evidence_log_ref': log}
    extensions = result['extensions'] = {}
    note = {'source': 'simulation', 'case_id': ident, 'actor': case['input']['actor']}
    if (profile, ident) in {('core-v1', 'QA-004'), ('permission-v1', 'ACL-010')}:
        result.update(status='blocked', reason='模拟前置条件不可用')
        json_write(directory / log, note | {'reason': result['reason']})
        return result
    passed = True
    if task != 'permission':
        invocation = result['invocation'] = {'id': 'sim-' + ident, 'state': 'SUCCEEDED', 'completion_ms': 820}
        extensions['first_output'] = marked(log, elapsed_ms=150)
        extensions['cost'] = marked(log, currency='CNY', amount='0.01', attempt_ids=[ident + '-1'])
        if ident == 'ED-003':
            result.update(status='failed', reason='模拟受理失败', invocation={'state': 'UNACCEPTED'})
            extensions.clear()
            passed = False
        if ident == 'QA-002' and profile == 'core-v1':
            result.update(status='failed', reason='模拟调用超时')
            invocation.update(state='TIMEOUT', completion_ms=1500)
            extensions['first_output'] = {'status': 'not_collected', 'reason': '终态前未观察到有效输出'}
            extensions['cost']['attempt_ids'].append(ident + '-retry-2')
            extensions['cost']['amount'] = '0.02'
            passed = False
        if ident == 'QA-003' and profile == 'core-v1':
            extensions['cost'] = {'status': 'not_collected', 'reason': '模拟供应商无账单'}
        if ident in ('QA-001', 'QA-002') and profile in RETRIEVAL_PROFILES:
            extensions['recovery'] = marked(log, expected_invocation_id=invocation['id'],
                                            observed_invocation_id=invocation['id'] if passed else 'sim-wrong-execution',
                                            terminal_confirmed=True, duplicate_counts={'writes': 0, 'calls': int(not passed), 'charges': 0})
    if task == 'qa':
        if profile in RETRIEVAL_PROFILES:
            result['retrieval'] = retrieval_sample(case, inventory, plan, log)
            if ident == 'QA-002' and profile == 'core-v1':
                result['retrieval'] = {'status': 'failed', 'reason': '模拟检索超时', 'request_ref': log,
                                       'mode': 'INDEXED', 'observation': 'rag_ranker'}
            if ident == 'QA-003' and profile == 'core-v1':
                result['retrieval'] = {'status': 'not_collected', 'reason': '模拟未能捕获排名'}
            if ident == 'QA-001':
                extensions['index_freshness'] = marked(log, modes={'keyword': interval(True), 'vector': interval(False)})
            note['retrieval'] = result['retrieval']
        else:
            result['input_context'] = {'status': 'captured', 'capture_ref': log, 'sources': [
                {'article_ref': ref, 'revision_no': inventory[ref]['revision_no']} for ref in case['input']['source_refs']]}
            note['input_context'] = result['input_context']['sources']
        if result['status'] == 'completed':
            expected = case['expected']
            result['answer'] = {'raw_ref': log, 'claims': []}
            note['response'] = expected['reference_answer']
            if expected['disposition'] == 'answer':
                result['answer'].update(claims=[{'text': expected['required_points'][0], 'verdict': 'correct'}],
                                        covered_points=[True] * len(expected['required_points']), false_refusal=False)
            else:
                result['answer']['correct_disposition'] = True
            if ident == 'QA-001':
                row = inventory[case['input']['source_refs'][0]]
                extensions['citations'] = marked(log, items=[{'citation': row['ref'], 'verdict': 'supported'}])
                extensions['version'] = marked(log, expected_ref=row['ref'], expected_revision_no=row['revision_no'],
                                               observed_ref=row['ref'], observed_revision_no=row['revision_no'])
            extensions['human_usable'] = marked(log, passed=True)
    elif task == 'edit' and result['status'] == 'completed':
        passed = edit_evidence(directory, result, case, inventory, snapshot)
        extensions['human_usable'] = marked(log, passed=passed)
    elif task == 'permission':
        passed = ident != 'ACL-001'
        operations = case['input']['operations']
        result['access'] = {'positive_control_passed': True, 'positive_control_ref': log, 'unexpected_access': not passed,
                            'observations': {name: {'unexpected': not passed and name == operations[0], 'evidence_ref': log} for name in operations}}
        note['operations'] = result['access']['observations']
        if ident in ('ACL-021', 'ACL-033'):
            channel = 'anonymous' if ident == 'ACL-033' else 'article_api'
            extensions['revocation'] = marked(log, channel=channel, **interval(True))
    extensions['e2e'] = marked(log, passed=passed)
    json_write(directory / log, note)
    return result


def simulate(directory, profile, snapshot):
    run, plan = prepare(directory, profile, 'simulated')
    _, cases, inventory = plan_for(profile)
    run.update(run_at=datetime.now(timezone.utc).isoformat(), runner='offline-simulation', application_commit='simulation',
               test_database='simulation', reviewers=['simulation'])
    run['execution'].update(timeout_ms=1500, cache_policy='simulation')
    if run['generation'] is not None:
        run['generation'].update(provider='simulation', model='simulation', model_version='simulation', prompt_or_action_version='simulation')
    (directory / 'evidence').mkdir()
    if profile in RETRIEVAL_PROFILES:
        run.update(elasticsearch_namespace='simulation-' + profile, index_generation='simulation', scope_evidence_ref='scope.json')
        run['retrieval'].update(mode='INDEXED', observation='rag_ranker', chunker_version='simulation')
        scope = {'active_article_ids': plan['allowed_article_ids'], 'visible_article_ids_by_actor': plan['visible_article_ids_by_actor'],
                 'capture_ref': 'evidence/scope.json'}
        json_write(directory / scope['capture_ref'], {'source': 'simulation', **scope})
        json_write(directory / run['scope_evidence_ref'], scope)
    json_write(directory / 'run.json', run)
    records = [sample(directory, case, inventory, plan, snapshot) for case in cases.values()]
    write_rows(directory / 'results.jsonl', records)
    summary = measure(directory)
    json_write(directory / 'summary.json', summary)
    return summary


def verify_negative(directory):
    results = directory / 'results.jsonl'
    records = [json.loads(line) for line in results.read_text(encoding='utf-8').splitlines()]
    first = records[0]
    mutations = {
        'missing-row': (records[1:], 'Missing primary results'),
        'missing-invocation': ([{key: value for key, value in first.items() if key != 'invocation'}, *records[1:]], 'invocation'),
        'missing-top-five': ([{key: value for key, value in first.items() if key != 'retrieval'}, *records[1:]], 'retrieval'),
    }
    invalid = deepcopy(records)
    invalid[0]['retrieval']['top5'][0]['article_id'] = 'outside-pool'
    mutations['outside-pool'] = (invalid, 'outside the actor')
    for name, (rows, reason) in mutations.items():
        candidate = directory / f'{name}.jsonl'
        write_rows(candidate, rows)
        try:
            measure(candidate)
        except ValueError as error:
            require(reason in str(error), f'{name}: unexpected validation error {error}')
        else:
            raise ValueError(f'{name}: an invalid simulated run was accepted')
        finally:
            candidate.unlink()


def main(directory, snapshot_path):
    validate(snapshot_path)
    data = json.loads(snapshot_path.read_text(encoding='utf-8'))
    snapshot = {article['id']: json.loads(article['canonical_json']) for article in data['articles']}
    directory.mkdir(parents=True, exist_ok=False, mode=0o700)
    reports = {profile: simulate(directory / profile, profile, snapshot) for profile in PROFILES}
    n = [reports[profile]['recorded_cases'] for profile in PROFILES]
    require(n == [90, 90, 20, 10, 40, 40], 'Unexpected simulated case distribution')
    core = reports['core-v1']
    require(core['metrics']['retrieval_hit_at_5']['denominator'] == 88, 'Missing telemetry must stay outside Hit@5')
    extended = core['extended_metrics']
    require(extended['necessary_evidence_at_5']['denominator'] == 20 and extended['recovery_success_rate']['value'] == 0.5
            and extended['duplicate_side_effects']['calls'] == 1 and extended['index_freshness']['vector']['right_censored'] == 1,
            'Simulated extension values differ from the expected observations')
    require(not extended['cost_per_effective_task']['complete']
            and extended['cost_per_effective_task']['currencies']['CNY']['cost_per_effective_task'] is None
            and reports['mixed-v1']['extended_metrics']['cost_per_effective_task']['complete'], 'Cost coverage was not propagated')
    require(reports['edit-v1']['metrics']['outside_selection_change_rate']['numerator'] == 1
            and reports['permission-v1']['metrics']['permission_violation_rate']['numerator'] == 1, 'Simulated violations were lost')
    verify_negative(directory / 'core-v1')
    json_write(directory / 'simulation.json', {'execution_kind': 'simulated', 'total_records': sum(n),
                                                'reports': {profile: f'{profile}/summary.json' for profile in reports}})
    print(f'Validated {sum(n)} simulated observations across {len(n)} runs. Reports: {directory}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--snapshot', type=Path, default=ROOT / 'snapshots/source-v1.json')
    args = parser.parse_args()
    try:
        main(args.directory, args.snapshot)
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        parser.exit(2, f'{error}\n')
