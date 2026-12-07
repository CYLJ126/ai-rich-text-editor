"""Pair all 180 fixed inputs and evaluate the actual delivered deltas."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
from collections import Counter

HERE=Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('coverage_formal_audit',HERE.parent/'concise-prompt-coverage-parts-formal'/'audit.py')
audit=importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)
PREVIOUS=audit.OUT
RUNS=HERE.parents[2]/'runs'
RUN_ROOT=Path(os.environ.get('ARTE_EVAL_RUN_ROOT',RUNS/'coverage-replay')).resolve()
assert RUN_ROOT.is_relative_to(RUNS) and RUN_ROOT!=RUNS
OUT=RUN_ROOT/'rag-concise-prompt-coverage-reconcile-formal'
audit.OUT=OUT


def same_inputs(group,case,old,new):
    values=('draft','quotation_answer','question','model_evidence','ranked_evidence','expected_language')
    assert all(old[k]==new[k] for k in values),(group,case)
    old_dossier=PREVIOUS/old['coverage_dossier']
    new_dossier=OUT/new['coverage_dossier']
    a,b=[audit.read(d/'execution.json')['invocation']['request'] for d in (old_dossier,new_dossier)]
    assert audit.normalized(a['input'],'')==audit.normalized(b['input'],'')
    assert all(a.get(k)==b.get(k) for k in ('binding','capability','providerOptions'))
    assert a['context']['budgetRef']==b['context']['budgetRef']
    assert old['verification']['sse']['effective']==524288
    if new['verification']['sse']:
        assert new['verification']['sse']['effective']==524288
    return str(old_dossier.relative_to(audit.ROOT))


def read_rows(partial):
    history={(r['group'],r['case_id']):r for r in map(json.loads,(PREVIOUS/'case-review.jsonl').read_text().splitlines())}
    rows=[]
    for group in ('core','mixed'):
        for item in audit.read(OUT/f'plan-{group}.json'):
            case=item['case_id']
            path=OUT/f'{group}-v1'/'evidence'/case/'verified-answer.json'
            if partial and not path.is_file():
                continue
            new=audit.inspect(group,item)
            old=history[group,case]
            new['old_dossier']=same_inputs(group,case,old,new)
            final=audit.read(path)
            new['guard']={k:final.get(k) for k in ('quote_candidacy','gap_candidacy','rejected_keys','deterministicGapCount','local_checks')}
            new['verification']['local_guard_ms']=final.get('local_guard_ms')
            rows.append((new,old))
    if not partial:
        assert len(rows)==len({(n['group'],n['case_id']) for n,_ in rows})==180
    return rows


def milestones(rows):
    groups={}
    for group in ('core','mixed','total'):
        selected=[x for x in rows if group=='total' or x[0]['group']==group]
        prior=[x[1] for x in selected]
        current=[x[0] for x in selected]
        left=audit.stats(prior)
        right=audit.stats(current)
        for k in ('frozen_points','question_points'):
            before=[r['coverage_grades'][k] for r in prior]
            after=[r['coverage_grades'][k] for r in current]
            right[k]['previous_coverage']=sum(s.count('1') for s in before)
            right[k]['complete_gains_vs_previous']=sum(a!='1' and b=='1' for x,y in zip(before,after,strict=True)
                                                    for a,b in zip(x,y,strict=True))
            right[k]['complete_losses_vs_previous']=sum(a=='1' and b!='1' for x,y in zip(before,after,strict=True)
                                                      for a,b in zip(x,y,strict=True))
        deltas={}
        for k in ('server_ms','client_ms'):
            deltas[k]=audit.timing([n['verification'][k]-o['verification'][k] for n,o in selected
                                   if n['verification'][k] is not None and o['verification'][k] is not None])
        right['local_guard_ms']=audit.timing([r['verification']['local_guard_ms'] for r in current])
        right['new_scope_issues']=[{'group':r['group'],'case_id':r['case_id'],'notes':r['review_of_delta']['scope_issues']}
                                   for r in current if r['review_of_delta'].get('scope_issues')]
        right['complete_transport_frames']=sum(bool(r['verification']['sse'] and r['verification']['sse']['bodyEnded']
                                                     and r['verification']['sse']['providerDone']) for r in current)
        right['rejected_model_keys']={
            'cases':sum(any((r['guard']['rejected_keys'] or {}).values()) for r in current),
            'keys':sum(sum(map(len,(r['guard']['rejected_keys'] or {}).values())) for r in current),
        }
        right['local_decisions']={k:sum(bool((r['guard']['local_checks'] or {}).get(k)) for r in current)
                                  for k in ('restored_paired_result','dropped_conflicting_gaps','dropped_conflicting_scope')}
        for rubric in ('frozen_points','question_points'):
            changes=[]
            missing=Counter()
            for n,o in selected:
                before=o['coverage_grades'][rubric]
                after=n['coverage_grades'][rubric]
                if before!=after:
                    changes.append({'group':n['group'],'case_id':n['case_id'],'before':before,'after':after})
                if rubric=='frozen_points':
                    draft=audit.BASES[n['group'],n['case_id']]['before']['review'][rubric]
                    for i,a in enumerate(after):
                        if a=='1':
                            continue
                        if not n['model_evidence'][i]:
                            missing['expected_evidence_not_in_model']+=1
                        elif draft[i]!='1':
                            missing['in_model_but_draft_not_complete']+=1
                        else:
                            missing['draft_complete_but_final_not_complete']+=1
            right[rubric]['changed_vs_previous']=changes
            if rubric=='frozen_points':
                right[rubric]['incomplete_point_breakdown']=dict(missing)
        groups[group]={'old':left,'new':right,'paired_delta':deltas}
    for group in ('core','mixed'):
        denied=audit.read(OUT/f'{group}-v1'/'evidence'/'negative-access-controls.json')
        assert len(denied)==20 and all(x['response']['ok'] and not x['response']['data']['allowed'] for x in denied)
        groups[group]['negative_denied']=len(denied)
    groups['total']['negative_denied']=sum(groups[g]['negative_denied'] for g in ('core','mixed'))
    return groups


def main():
    cli=argparse.ArgumentParser()
    cli.add_argument('--partial',action='store_true')
    cli.add_argument('--review',type=Path)
    cli.add_argument('--group',choices=('core','mixed'))
    args=cli.parse_args()
    rows=read_rows(args.partial)
    if not args.review:
        for n,o in rows:
            if args.group and n['group']!=args.group:
                continue
            if n['coverage_answer']==o['coverage_answer'] and not n['changed'] and not n['gap_candidates'] and n['verification']['accepted']:
                continue
            print(n['group'],n['case_id'],n['quotation_grades']['question_points'],o['coverage_grades']['question_points'],n['question'])
            print('old quotes',[x['quote'] for x in o['recovered_quotes']],'gaps',o['preserved_gaps'])
            print('new quotes',[x['quote'] for x in n['recovered_quotes']],'gaps',n['preserved_gaps'])
            print('new guard',n['guard'],'status',n['verification']['state'],n['verification']['reason'])
        return
    reviews=audit.read(args.review)
    expected={n['group']+'/'+n['case_id'] for n,o in rows
              if n['coverage_answer']!=o['coverage_answer'] or n['changed'] or n['gap_candidates']}
    assert expected<=reviews.keys() and reviews.keys()<={n['group']+'/'+n['case_id'] for n,_ in rows},expected-reviews.keys()
    for n,o in rows:
        audit.assess(n,reviews.get(n['group']+'/'+n['case_id'],{}))
        n['prior_coverage_answer']=o['coverage_answer']
        n['prior_coverage_grades']=o['coverage_grades']
        n['prior_coverage_verification']=o['verification']
    report={'compared_to':'../rag-concise-prompt-coverage-parts-formal/report.json',
            'historical_520':'../rag-bm25-formal/report.json','output_tokens':1024,'sse_limit_bytes':524288,
            'pairs':'case-review.jsonl','evidence_index':'evidence-index.json','semantic_review':'delta-review.json','scoring_scope':'../rag-concise-prompt-evidence-selection-formal/scoring-scope.json',
            'summary':milestones(rows)}
    audit.write(OUT/'report.json',report)
    audit.write(OUT/'evidence-index.json',[{k:n[k] for k in ('group','case_id','raw_draft_dossier','quotation_dossier','old_dossier','coverage_dossier')}
                                          for n,_ in rows])
    file=OUT/'case-review.jsonl'
    file.write_text(''.join(json.dumps(n,ensure_ascii=False)+'\n' for n,_ in rows))
    file.chmod(0o600)
    print(json.dumps(report['summary']['total'],ensure_ascii=False,indent=2))

if __name__=='__main__':
    main()
