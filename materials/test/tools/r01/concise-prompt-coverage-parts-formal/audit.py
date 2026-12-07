"""Audit the frozen paired replay, then apply a separate review of delivered deltas."""
from collections import Counter
from decimal import Decimal
from hashlib import sha256
from math import ceil
from pathlib import Path
from statistics import median
import argparse
import json
import re
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / 'concise-prompt-formal'))
from proofs import ROOT, BASE, DATA, audit_run, evidence_cells, normalized, read, write

OUT = ROOT / 'rag-concise-prompt-coverage-parts-formal'
PRIOR = ROOT / 'rag-concise-prompt-evidence-selection-formal'
BASES = {(r['group'], r['case_id']): r for r in map(json.loads, (PRIOR / 'case-review.jsonl').read_text().splitlines())}


def digest(value):
    return sha256(value.encode()).hexdigest()


def inspect(group, item):
    case = item['case_id']
    row = BASES[group, case]
    target = OUT / f'{group}-v1' / 'evidence' / case
    capture = read(target / 'capture.json')
    answer = read(target / 'verified-answer.json')
    assert capture['finalized'] and capture['input_pair_verified'] and capture['same_frozen_input_except_instruction']
    metrics, request, auth, model_output, _ = audit_run(target, False)
    checked_dir = ROOT / item['checked_relpath']
    draft_dir = ROOT / item['draft_relpath']
    original = read(draft_dir / 'execution.json')['invocation']['request']
    checked_request = read(checked_dir / 'execution.json')['invocation']['request']
    assert normalized(request['input'], '') == normalized(checked_request['input'], '') == normalized(original['input'], '')
    for field in ('binding', 'capability', 'providerOptions'):
        assert request.get(field) == checked_request.get(field) == original.get(field), (group, case, field)
    limits = [{k: v for k,v in x['options'].items() if k != 'deadline'} for x in (request, checked_request, original)]
    assert limits[0] == limits[1] == limits[2]
    assert request['context']['budgetRef'] == checked_request['context']['budgetRef'] == original['context']['budgetRef'] == item['budget_ref']
    assert request['input']['options']['maxOutputTokens'] == 1024
    if metrics['sse']:
        assert metrics['sse']['effective'] == 524288 and metrics['sse']['configured'] == 262144
    ranked = read(target / 'retrieval.json')
    origin = read(BASE / f'{group}-v1' / 'evidence' / case / 'capture.json')['retrieval']
    assert {k: v for k, v in ranked.items() if k not in ('source', 'replay')} == origin
    assert len(ranked['items']) == auth['ranking_size'] == 5
    assert auth['model_evidence'] == row['model_evidence'] and auth['ranked_evidence'] == row['ranked_evidence']
    assert len(auth['rest_permissions']) == 10 and all(x['decision']['allowed'] for x in auth['rest_permissions'])
    sent = request['input']['messages'][0]['content'][0]['text']
    template, content = sent.split('\n\n', 1)
    args = json.loads(content)
    language = item['expected_language']
    assert language == row['language_expected'] and template == read(OUT / 'prompts.json')['templates'][language]
    assert args['originalQuestion'] == row['question'] == DATA[case]['input']['question']
    assert args['draftAnswer'] == row['before']['text'] == read(draft_dir / 'capture.json')['proposal']['text']
    assert args['verifiedQuotationAnswer'] == row['after']['text'] == read(checked_dir / 'verified-answer.json')['answer']
    assert digest(args['draftAnswer']) == item['draft_sha256'] == answer['draft_sha256']
    assert digest(args['verifiedQuotationAnswer']) == item['checked_sha256'] == answer['checked_sha256']
    assert digest(sent) == item['prompt_sha256']
    sources = {}
    for part, source, rank, old in zip(request['input']['messages'][0]['content'][1:],
                                      request['input']['sources'], ranked['items'], row['sources'], strict=True):
        evidence = json.loads(part['text'])
        assert source == old['source'] and rank['reference'] == source['resource']
        assert evidence['text'] == old['text'] == rank['modelPassage']
        assert evidence['citationId'] == source['citationId'] and digest(evidence['text']) == source['excerptDigest']
        sources[evidence['citationId']] = evidence['text']
    prefix = args['verifiedQuotationAnswer']
    recovered = answer['recoveredQuotes']
    gaps = answer['preservedGaps']
    final = answer['answer']
    assert final == '\n'.join([prefix, *(q['quote'] + ' [citationId:' + q['citationId'] + ']' for q in recovered), *gaps])
    for q in recovered:
        assert q['quote'] in sources[q['citationId']]
        assert any(all(candidate[k] == q[k] for k in ('quote','citationId')) for candidate in args['candidateSourceSentences'])
    assert set(gaps) <= {option['text'] for option in args['missingEvidenceNotes']}
    initial_keys = {k: row['after']['review'][k] for k in ('frozen_points', 'question_points', 'language', 'language_pass', 'wrong_cites', 'unsupported', 'notes')}
    before_marks, before_malformed, before_tail = evidence_cells(request['input']['sources'], prefix)
    marks, malformed, tail = evidence_cells(request['input']['sources'], final)
    assert marks[:len(before_marks)] == before_marks and len(marks) - len(before_marks) == len(recovered)
    assert malformed == before_malformed and tail == before_tail
    assert all(m['canonical'] for m in marks[len(before_marks):])
    started = next((e['start_ms'] for e in capture['trace'] if e['route'] == '/article/ai/conversations/create'), None)
    seen = next((e['end_ms'] for e in reversed(capture['trace']) if e['route'] == '/article/ai/proposal'
                 and (e.get('data') or {}).get('resultDigest')), None)
    return {
        'group': group, 'case_id': case, 'question': row['question'], 'expected_language': language,
        'required_frozen': row['required_frozen'], 'question_specific_rubric': row['question_specific_rubric'],
        'ranked_evidence': row['ranked_evidence'], 'model_evidence': row['model_evidence'],
        'draft': args['draftAnswer'], 'quotation_answer': prefix, 'coverage_answer': final,
        'quotation_grades': initial_keys, 'quotation_accepted': row['verification']['accepted'],
        'quotation_stage_server_ms': row['verification']['completion_ms'],
        'quotation_citations': len(before_marks) + len(before_malformed) + bool(before_tail),
        'coverage_citations': len(marks) + len(malformed) + bool(tail), 'coverage_exact_citations': sum(mark['canonical'] for mark in marks),
        'source_candidate_count': len(args['candidateSourceSentences']), 'source_candidates': args['candidateSourceSentences'],
        'gap_candidates': args['missingEvidenceNotes'], 'changed': final != prefix,
        'verification': {'decision': answer['decision'], 'accepted': answer['accepted'], 'reason': answer['reason'],
                         'state': capture.get('invocation_state'), 'raw_model_output': model_output, 'server_ms': metrics['completion_ms'],
                         'client_ms': round(seen - started) if seen is not None and started is not None and seen >= started else None,
                         'sse': metrics['sse'], 'finish': metrics['provider_finish'], 'error': metrics['error'], 'output_tokens': metrics['output_tokens'],
                         'settled_cny': metrics['settled_cny']},
        'permission_checks': len(auth['rest_permissions']),
        'raw_draft_dossier': str(draft_dir.relative_to(ROOT)), 'quotation_dossier': str(checked_dir.relative_to(ROOT)),
        'coverage_dossier': str(target.relative_to(OUT)), 'recovered_quotes': recovered, 'preserved_gaps': gaps,
    }


def timing(values):
    a = sorted(v for v in values if v is not None)
    return {'n': len(a), 'p50_ms': median(a) if a else None, 'p95_ms': a[ceil(.95 * len(a)) - 1] if a else None,
            'max_ms': max(a) if a else None}


def assess(row, review):
    before = row['quotation_grades']
    after = {**before, 'wrong_cites': list(before['wrong_cites']), 'unsupported': list(before['unsupported']), 'notes': list(before['notes'])}
    for k in ('question_points','frozen_points'):
        after[k] = review.get(k, before[k])
        assert len(after[k]) == len(before[k])
    assert len(review.get('added_quote_review', [])) == len(row['recovered_quotes'])
    assert len(review.get('added_gap_review', [])) == len(row['preserved_gaps'])
    after['language'] = review.get('language', before['language'])
    after['language_pass'] = after['language'] == row['expected_language']
    after['wrong_cites'] += review.get('new_wrong_cites', [])
    after['unsupported'] += review.get('new_unsupported', [])
    after['notes'] += review.get('notes', [])
    row['coverage_grades'] = after
    row['review_of_delta'] = review
    return row


def stats(rows):
    verification = [r['verification'] for r in rows]
    valid_latency = [x for x in verification if x['state'] == 'SUCCEEDED' and x['finish'] == ['STOP']]
    known_finish = [x for x in verification if x['finish']]
    report = {
        'cases': len(rows), 'same_frozen_top5_and_ordered_input': len(rows),
        'permissions_allowed': sum(r['permission_checks'] for r in rows), 'accepted_guard_verdicts': sum(v['accepted'] for v in verification),
        'changed_answers': sum(r['changed'] for r in rows), 'source_quotes_added': sum(len(r['recovered_quotes']) for r in rows),
        'decisions': dict(Counter(v['decision'] for v in verification)),
        'empty_guard_options': sum(not r['source_candidate_count'] and not r['gap_candidates'] for r in rows),
        'cases_with_fallback_at_any_stage': sum(not r['quotation_accepted'] or not r['verification']['accepted'] for r in rows),
        'draft_gap_notes_appended': sum(len(r['preserved_gaps']) for r in rows),
        'prior_quotation_fallbacks': sum(not r['quotation_accepted'] for r in rows),
        'coverage_fallbacks': [{'case_id': r['case_id'], 'group': r['group'], 'reason': r['verification']['reason']}
                               for r in rows if not r['verification']['accepted']],
        'coverage_fallback_counts': dict(Counter(v['reason'] for v in verification if not v['accepted'])),
        'inference_states': dict(Counter(v['state'] for v in verification)),
        'observed_model_finish': dict(Counter(','.join(v['finish']) for v in known_finish)),
        'terminal_frames_missing': [{'group': r['group'], 'case_id': r['case_id'], 'reason': r['verification']['reason']}
                                    for r in rows if not r['verification']['finish']],
        'peak_response_bytes': max((v['sse']['received'] for v in verification if v['sse']), default=None),
        'responses_over_256_KiB': sum(v['sse']['received'] > 262144 for v in verification if v['sse']),
        'response_limit_failures': sum(bool(v['error'] and v['error']['code'] == 'RESPONSE_TOO_LARGE') for v in verification),
        'model_output_truncations': sum('LENGTH' in v['finish'] for v in verification),
        'incremental_server': timing([v['server_ms'] for v in valid_latency]),
        'incremental_client': timing([v['client_ms'] for v in valid_latency]),
        'settled_evaluation_cost_cny': str(sum((Decimal(v['settled_cny']) for v in verification if v['settled_cny']), Decimal(0))),
        'settled_count': sum(v['settled_cny'] is not None for v in verification),
        'quotation_citations': sum(r['quotation_citations'] for r in rows),
        'coverage_citations': sum(r['coverage_citations'] for r in rows),
        'coverage_exact_citations': sum(r['coverage_exact_citations'] for r in rows),
        'new_wrong_cites': [{'group': r['group'], 'case_id': r['case_id'], 'notes': r['review_of_delta']['new_wrong_cites']}
                            for r in rows if r['review_of_delta'].get('new_wrong_cites')],
        'new_unsupported': [{'group': r['group'], 'case_id': r['case_id'], 'notes': r['review_of_delta']['new_unsupported']}
                            for r in rows if r['review_of_delta'].get('new_unsupported')],
        'retained_required_gaps': [{'group': r['group'], 'case_id': r['case_id'], 'notes': r['review_of_delta']['retained_required_gaps']}
                                   for r in rows if r['review_of_delta'].get('retained_required_gaps')],
        'required_gaps_still_omitted': [{'group': r['group'], 'case_id': r['case_id'], 'notes': r['review_of_delta']['required_gaps_still_omitted']}
                                        for r in rows if r['review_of_delta'].get('required_gaps_still_omitted')],
        'english': {'total': sum(r['expected_language'] == 'en' for r in rows),
                    **{k: sum(r['expected_language'] == 'en' and r[k + '_grades']['language_pass'] for r in rows)
                       for k in ('quotation', 'coverage')}},
        'language_violations': {k: [{'group': r['group'], 'case_id': r['case_id']} for r in rows if not r[k + '_grades']['language_pass']]
                                for k in ('quotation', 'coverage')},
    }
    for rubric in ('frozen_points', 'question_points'):
        pairs = [(r, r['quotation_grades'][rubric], r['coverage_grades'][rubric]) for r in rows]
        report[rubric] = {'total': sum(len(b) for _, b, _ in pairs), 'quotation': sum(b.count('1') for _, b, _ in pairs),
                          'coverage': sum(a.count('1') for _, _, a in pairs),
                          'gain': sum(b != '1' and a == '1' for _, left, right in pairs for b, a in zip(left, right, strict=True)),
                          'loss': sum(b == '1' and a != '1' for _, left, right in pairs for b, a in zip(left, right, strict=True)),
                          'changed': [{'group': r['group'], 'case_id': r['case_id'], 'before': b, 'after': a} for r,b,a in pairs if b != a]}
    return report


def main():
    cli = argparse.ArgumentParser()
    cli.add_argument('--review', type=Path)
    cli.add_argument('--partial', action='store_true')
    args = cli.parse_args()
    rows = []
    for g in ('core','mixed'):
        for item in read(OUT / f'plan-{g}.json'):
            d = OUT / f'{g}-v1' / 'evidence' / item['case_id']
            if args.partial and not (d / 'verified-answer.json').is_file():
                continue
            rows.append(inspect(g, item))
    if not args.partial:
        assert len(rows) == len({(r['group'],r['case_id']) for r in rows}) == 180
    if not args.review:
        for row in rows:
            if row['changed'] or row['gap_candidates'] or not row['verification']['accepted']:
                print(row['group'], row['case_id'], row['quotation_grades']['question_points'], row['question'])
                print('quotes', row['recovered_quotes'], 'gaps', row['preserved_gaps'])
                if not row['verification']['accepted']:
                    print('fallback', row['verification']['reason'], row['verification']['raw_model_output'])
        if not args.partial:
            write(OUT / 'evidence-index.json', [{k:r[k] for k in ('group','case_id','raw_draft_dossier','quotation_dossier','coverage_dossier')}
                                               for r in rows])
        return
    reviews = read(args.review)
    expected = {r['group'] + '/' + r['case_id'] for r in rows if r['changed'] or r['gap_candidates']}
    assert expected <= reviews.keys(), expected - reviews.keys()
    assert reviews.keys() <= {r['group'] + '/' + r['case_id'] for r in rows}
    rows = [assess(r, reviews.get(r['group'] + '/' + r['case_id'], {})) for r in rows]
    report = {g: stats([r for r in rows if g == 'total' or r['group'] == g]) for g in ('core','mixed','total')}
    for g in ('core','mixed'):
        denied = read(OUT / f'{g}-v1' / 'evidence' / 'negative-access-controls.json')
        assert len(denied) == 20 and all(x['response']['ok'] and not x['response']['data']['allowed'] for x in denied)
        report[g]['permissions_negative_denied'] = len(denied)
    report['total']['permissions_negative_denied'] = sum(report[g]['permissions_negative_denied'] for g in ('core','mixed'))
    handle = OUT / 'case-review.jsonl'
    handle.write_text(''.join(json.dumps(x, ensure_ascii=False) + '\n' for x in rows))
    handle.chmod(0o600)
    write(OUT / 'report.json', {'compared_to':'../rag-concise-prompt-evidence-selection-formal/report.json',
           'historical_520':'../rag-bm25-formal/report.json',
           'scoring_scope':'../rag-concise-prompt-evidence-selection-formal/scoring-scope.json',
           'cases':'case-review.jsonl', 'evidence_index':'evidence-index.json', 'semantic_review':'delta-review.json',
           'output_tokens':1024, 'effective_response_limit_bytes':524288,
           'client_measurement':'From coverage conversation creation to the first observed persisted proposal. Includes polling.',
           'semantic_scope':'Previous grades for byte-identical prefixes; new quotes and retained notes assessed as deltas. Independent manual review is pending.',
           'summary':report})
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
