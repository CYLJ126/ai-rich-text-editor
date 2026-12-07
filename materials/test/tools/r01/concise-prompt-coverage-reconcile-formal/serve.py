"""Start or stop only the two new prompt evaluation clones."""
from hashlib import file_digest
from pathlib import Path
from subprocess import DEVNULL, Popen, run
import json
import os
import signal
import sys
import time

os.umask(0o077)
test=Path(__file__).resolve().parents[3]
local=test/'.local/r01'
runs=test/'runs'
run_root=Path(os.environ.get('ARTE_EVAL_RUN_ROOT',runs/'coverage-replay')).resolve()
assert run_root.is_relative_to(runs) and run_root!=runs
out=run_root/'rag-concise-prompt-coverage-reconcile-formal'
runtime=local/'concise-prompt-formal'
journal=runtime/'instances.json'
instances=json.loads(journal.read_text())
action=sys.argv[1]
assert action in ('start','stop')
jar=local/'coverage-eval.jar'
with jar.open('rb') as f:
    jar_sha=file_digest(f,'sha256').hexdigest()
for group,expected in [('core',12751),('mixed',12752)]:
    info=instances[group]
    assert info['database']==f'arte_eval_r01_{group}_prompt' and info['port']==expected
    directory=runtime/group
    def listeners():
        return run(['lsof','-nP','-t',f'-iTCP:{expected}','-sTCP:LISTEN'],capture_output=True,text=True).stdout.split()
    pids=listeners()
    assert not pids or pids==[str(info['pid'])]
    if pids:
        os.kill(info['pid'],signal.SIGTERM)
        for _ in range(80):
            if not listeners():
                break
            time.sleep(.25)
        else:
            raise RuntimeError('Could not stop the isolated app')
    info['pid']=None
    if action=='start':
        prop=directory/'application.properties'
        settings=dict(line.split('=',1) for line in prop.read_text().splitlines() if '=' in line and not line.startswith(('#','!')))
        assert settings['server.address']=='127.0.0.1' and settings['server.port']==str(expected)
        assert f'/{info["database"]}' in settings['spring.r2dbc.url']
        plan=json.loads((out/f'plan-{group}.json').read_text())
        assert len(plan)==90 and len({case['execution_key'] for case in plan})==90
        env=os.environ.copy()
        env['ARTE_EVAL_SSE_KEYS']=','.join(case['execution_key'] for case in plan)
        fixture=out/'fixtures'/f'{group}.json'
        assert set(json.loads(fixture.read_text()))=={case['tag'] for case in plan}
        env['SPRING_APPLICATION_JSON']=json.dumps({'arte.eval.frozen-output-cap.enabled':True,
            'arte.eval.frozen-output-cap.file':str(fixture)})
        with (directory/'coverage-reconcile-formal-app.log').open('ab') as log:
            proc=Popen(['java','-Xms128m','-Xmx512m','-XX:ActiveProcessorCount=2','-jar',str(jar),
                '--spring.config.additional-location=file:'+str(prop),
                '--arte.ai-local-embedding.provider=bge-small','--arte.article.search.semantic.enabled=true',
                '--arte.article.search.qa-enabled=true','--logging.level.root=INFO',
                '--logging.level.com.arte.app.diagnostics.AiHttpObservationFilter=INFO'],
                stdin=DEVNULL,stdout=log,stderr=log,cwd=directory,env=env,start_new_session=True)
        info['pid']=proc.pid
    info['jar_sha256']=jar_sha
    journal.write_text(json.dumps(instances,indent=2)+'\n')
    print(group,action,info['pid'])
