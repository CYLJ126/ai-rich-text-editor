"""Verify replay integrity and expose the raw answers for frozen-point review."""
from hashlib import sha256
from pathlib import Path
import argparse
import json
import re
import sys

HERE=Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent/'concise-prompt'))
from audit import ROOT, BASE, read, write, stream, citation_metrics, bytesize

OUT=ROOT/'rag-concise-prompt-revision-formal'
DATA={x['id']:x for x in map(json.loads,(HERE.parents[2]/'dataset.jsonl').read_text().splitlines())}

MALFORMED=re.compile(r'[\[［【]\s*citation(?:Id)?[\s"]*[:：][^\]］】\n]*[\]］】]',re.I)
EMBEDDED=re.compile(r'(?<![a-f0-9])[a-f0-9]{64}(?![a-f0-9])',re.I)
LANG_STRIP=re.compile(r'`[^`]*`|https?://\S+|\[[^\]]*\]|（英文原文[^）]*）')

def normalized(input,unified_prompt):
    messages=[]
    for original in input['messages']:
        msg={k:v for k,v in original.items() if k!='messageId'}
        if not messages:
            a,*rest=msg['content']
            msg['content']=[{**a,'text':unified_prompt},*rest]
        messages.append(msg)
    return {**input,'messages':messages}

def evidence_cells(path,answer):
    mark,tail=citation_metrics(answer,path)
    rawids=[source['citationId'] for source in path]
    for c in mark:
        c['canonical']=c['resolved_id'] is not None and c['text']=='[citationId:'+c['resolved_id']+']'
        c['position']=rawids.index(c['resolved_id'])+1 if c['resolved_id'] in rawids else None
        c['complete_id']=c['resolved_id'] is not None and c['exact']
    malformed=[]
    for m in MALFORMED.finditer(answer):
        if any((a['start'],a['end'])==m.span() for a in mark):
            continue
        hit=EMBEDDED.findall(m.group())
        idx=rawids.index(hit[0])+1 if len(hit)==1 and hit[0] in rawids else None
        malformed.append({'text':m.group(),'embedded_source_position':idx,'start':m.start(),'end':m.end()})
    return mark,malformed,tail.group() if tail else None

def detect_language(text):
    plain=LANG_STRIP.sub('',text)
    han=len(re.findall(r'[\u3400-\u9fff]',plain))
    latin=len(re.findall(r'[a-zA-Z]+',plain))
    return ('zh' if han>=3 and han>=0.35*latin else 'en' if latin>=3 else 'unclear'),[han,latin]

def expected_language(x):
    q=x['input']['question']
    if re.search(r'(?i)\buse Chinese\b|用中文',q): return 'zh'
    if re.search(r'(?i)\bin English\b|用英文',q): return 'en'
    return detect_language(q)[0]

def audit_run(directory, historical):
    capture=read(directory/'capture.json')
    auth=read(directory/'authorization.json')
    audit=read(directory/'execution.json')
    result=stream(audit)
    if capture['status']=='completed':
        assert capture['proposal']['text']==result[0],directory
    request=audit['invocation']['request']
    text,finish=result
    mark,malformed,tail=evidence_cells(request['input']['sources'],text)
    lang,counts=detect_language(text)
    completion=capture.get('completion_ms') if not historical else capture.get('invocation',{}).get('completion_ms')
    usage=audit['attempts'][-1]['usage']
    first_ms=None
    from datetime import datetime
    start=datetime.fromisoformat(audit['invocation']['acceptedAt'])
    for event in audit['events']:
        if event['kind']=='OUTPUT' and any(p['type']=='text-delta' and p.get('text','').strip() for p in event['payload'].get('events',[])):
            first_ms=round((datetime.fromisoformat(event['occurredAt'])-start).total_seconds()*1000)
            break
    metrics={'status':capture['status'],'language':lang,'language_counts':counts,'provider_finish':finish,
        'error':audit['invocation'].get('error'),'sse':capture.get('sse') if historical else capture.get('http_response_observation'),
        'output_tokens':usage['outputTokens'],'input_tokens':usage['inputTokens'],'output_utf8_bytes':bytesize(text),
        'completion_ms':completion,'first_output_ms':first_ms,'mark_count':len(mark)+len(malformed)+(tail is not None),
        'marks':mark,'malformed':malformed,'tail':tail,
        'settled_cny':next((s['charge']['amount'] for s in audit['settlements'] if s['state']=='SETTLED' and s['charge']['currency']=='CNY'),None)}
    return metrics,request,auth,text,capture

def audit_pair(group,plan):
    key=plan['case_id']
    ans=DATA[key]
    hist=BASE/f'{group}-v1'/'evidence'/key
    latest=OUT/f'{group}-v1'/'evidence'/key
    old,oldreq,oldauth,oldtext,histcap=audit_run(hist,True)
    new,newreq,newauth,newtext,newcap=audit_run(latest,False)
    assert newcap['input_pair_verified'] and newcap['same_frozen_input_except_instruction']
    q=ans['input']['question']
    sent=newreq['input']['messages'][0]['content'][0]['text']
    assert sent==read(OUT/'prompts.json')['new']+'\n\n'+q
    assert plan['prompt_sha256']==sha256(sent.encode()).hexdigest()
    assert newreq['context']['budgetRef']==oldreq['context']['budgetRef']==plan['budget_ref']
    for field in ['binding','capability','providerOptions']:
        assert newreq.get(field)==oldreq.get(field)
    orig=oldreq['input']['messages'][0]['content'][0]['text']
    assert normalized(newreq['input'],orig)==normalized(oldreq['input'],orig)
    assert newreq['input']['options']['maxOutputTokens']==1024
    rank=read(latest/'retrieval.json')
    assert {k:v for k,v in rank.items() if k not in ('replay','source')}==histcap['retrieval']
    assert len(rank['items'])==newauth['ranking_size']==5
    real_sources=[]
    for p,source,item in zip(newreq['input']['messages'][0]['content'][1:],newreq['input']['sources'],rank['items'],strict=True):
        source_text=json.loads(p['text'])['text']
        assert sha256(source_text.encode()).hexdigest()==source['excerptDigest']
        assert item['modelPassage']==source_text and item['reference']==source['resource'],(group,key)
        matches=[i for i,a in enumerate(ans['evidence'],1) if a['quote'] in source_text]
        real_sources.append({'source':source,'text':source_text,'required_point_candidates':matches})
    assert oldauth['model_evidence']==newauth['model_evidence']
    assert oldauth['ranked_evidence']==newauth['ranked_evidence']
    permissions=newauth['rest_permissions']
    assert len(permissions)==10 and all(p['decision']['allowed'] for p in permissions)
    if new['sse']:
        assert new['sse']['effective']==524288 and new['sse']['configured']==262144
    return {'group':group,'case_id':key,'question':q,'required_points':ans['expected']['required_points'],
        'evidence':ans['evidence'],'language_expected':expected_language(ans),
        'old':old,'new':new,'sources':real_sources,'old_text':oldtext,'new_text':newtext,
        'required_top5':newauth['ranked_evidence'],'required_in_model':newauth['model_evidence'],
        'top5_same':True,'same_input_except_prompt':True,'permission_checks':len(permissions),
        'historical_ref':str(hist.relative_to(ROOT)),'new_evidence_ref':str(latest.relative_to(ROOT))}

def collect(partial):
    output=[]
    for group in ('core','mixed'):
        for plan in read(OUT/f'plan-{group}.json'):
            f=OUT/f'{group}-v1'/'evidence'/plan['case_id']/'capture.json'
            if partial and (not f.is_file() or not read(f).get('finalized')):
                continue
            output.append(audit_pair(group,plan))
    return output

def line(record,side,limit):
    answer=record[side+'_text']
    changes=[(m['start'],m['end'],str(m['position'] or '?')) for m in record[side]['marks']]
    changes.extend((m['start'],m['end'],'!'+str(m['embedded_source_position'] or '?')) for m in record[side]['malformed'])
    for a,b,m in sorted(changes,reverse=True):
        answer=answer[:a]+'['+m+']'+answer[b:]
    compact=re.sub(r'\s+',' ',answer)
    return compact if len(compact)<=limit else compact[:limit]+'…['+str(len(compact))+']'

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('first',type=int,nargs='?',default=1)
    parser.add_argument('last',type=int,nargs='?',default=90)
    parser.add_argument('--limit',type=int,default=520)
    parser.add_argument('--old',action='store_true')
    parser.add_argument('--group',choices=['core','mixed'])
    parser.add_argument('--write',action='store_true')
    args=parser.parse_args()
    rows=collect(not args.write)
    if args.write:
        assert len(rows)==180
        file=OUT/'proof-index.jsonl'
        file.write_text(''.join(json.dumps(x,ensure_ascii=False)+'\n' for x in rows))
        file.chmod(0o600)
    pairs={(r['case_id'],r['group']):r for r in rows}
    for n in range(args.first,args.last+1):
        cid=f'QA-{n:03d}'
        matching=[pairs.get((cid,g)) for g in ([args.group] if args.group else ['core','mixed'])]
        if not any(matching):
            continue
        specimen=next(r for r in matching if r)
        print(cid,' | '.join(specimen['required_points']))
        for row in [r for r in matching if r]:
            print(row['group'][0],row['required_in_model'],line(row,'new',args.limit))
            if args.old:
                print('prev',line(row,'old',args.limit))
