#!/usr/bin/env python3
"""在隔离环境验证导出 Worker 中断后跨实例重扫和固定修订下载。"""
import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import selectors
import subprocess
import uuid


SCRIPTS = Path(__file__).resolve().parent
EXPORT = runpy.run_path(str(SCRIPTS / 'article-export-revocation.py'))
WORKSPACE = EXPORT['WORKSPACE']
SEARCH = EXPORT['SEARCH']
STATUS = EXPORT['STATUS']
GATE = 'arte_s13_export_finish_gate'


def query(mysql, statement, admin=False):
    return subprocess.check_output(WORKSPACE['mysql_command'](mysql, admin=admin), input=statement,
                                   text=True, timeout=18).strip()


def export_job(mysql, scope, article_id):
    statement = f"""
        SELECT JSON_OBJECT('id', id, 'state', state, 'revision', revision_no, 'format', format,
                           'subject', subject_id, 'created', created_at, 'bytes', OCTET_LENGTH(payload),
                           'sha256', LOWER(SHA2(payload, 256)))
        FROM arte_article_export WHERE tenant_id={WORKSPACE['sql_value'](scope['tenantId'])}
          AND workspace_id={WORKSPACE['sql_value'](scope['workspaceId'])}
          AND article_id={WORKSPACE['sql_value'](article_id)};
    """
    row, = query(mysql, statement).splitlines()
    return json.loads(row)


@contextmanager
def refuse_ready_commit(mysql, article_id):
    # Only the isolated drill database gets these objects. No business row is edited by the fault injector.
    query(mysql, f"""
        CREATE TABLE {GATE} (id INT PRIMARY KEY, veto BOOLEAN NOT NULL) ENGINE=InnoDB;
        INSERT INTO {GATE} VALUES (1, TRUE);
        """, admin=True)
    try:
        query(mysql, f"""
            DELIMITER //
            CREATE TRIGGER {GATE}_trigger BEFORE UPDATE ON arte_article_export FOR EACH ROW
            BEGIN
                DECLARE veto_ready BOOLEAN;
                IF OLD.article_id = {WORKSPACE['sql_value'](article_id)}
                    AND OLD.state = 'PENDING' AND NEW.state = 'READY' THEN
                    SELECT veto INTO veto_ready FROM {GATE} WHERE id = 1 FOR UPDATE;
                    IF veto_ready THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Isolated export commit interrupted';
                    END IF;
                END IF;
            END//
            DELIMITER ;
            """, admin=True)
        with subprocess.Popen(WORKSPACE['mysql_command'](mysql, admin=True),
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as session:
            try:
                session.stdin.write(f'SET SESSION wait_timeout=90; START TRANSACTION;\n'
                                    f'SELECT CONNECTION_ID() FROM {GATE} WHERE id=1 FOR UPDATE;\n')
                session.stdin.flush()
                with selectors.DefaultSelector() as ready:
                    ready.register(session.stdout, selectors.EVENT_READ)
                    assert ready.select(timeout=8), 'The isolated MySQL fixture did not acquire its gate'
                    blocker = int(session.stdout.readline())
                yield blocker
            finally:
                try:
                    session.communicate('ROLLBACK;\n', timeout=8)
                except subprocess.TimeoutExpired:
                    session.kill()
                    session.communicate()
            assert session.returncode == 0
    finally:
        # Metadata lock acquisition also waits for the interrupted UPDATE to leave its transaction.
        query(mysql, f"""SET SESSION lock_wait_timeout=10;
            DROP TRIGGER IF EXISTS {GATE}_trigger;
            DROP TABLE {GATE};""", admin=True)


def waiting_for_ready(mysql, blocker):
    statement = f"""
        SELECT COUNT(DISTINCT w.REQUESTING_THREAD_ID)
        FROM performance_schema.data_lock_waits w
        JOIN performance_schema.threads b ON b.THREAD_ID=w.BLOCKING_THREAD_ID
        JOIN performance_schema.data_locks l
          ON l.ENGINE=w.ENGINE AND l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
        WHERE b.PROCESSLIST_ID={blocker} AND l.OBJECT_SCHEMA=DATABASE()
          AND l.OBJECT_NAME='{GATE}' AND l.INDEX_NAME='PRIMARY' AND l.LOCK_STATUS='WAITING';
    """
    return int(query(mysql, statement, admin=True)) == 1


def exercise(first, project, scope, directory, bearer):
    mysql = WORKSPACE['isolated_service'](project, 'mysql')
    post, successful = WORKSPACE['post'], WORKSPACE['successful']
    wait = SEARCH['await_result']
    run = uuid.uuid4().hex[:12]
    original, newest = f'handoffFirst{run}', f'handoffLatest{run}'

    def api(port, path, body, key=None):
        return successful(post(port, '/arte/' + path, body, bearer, key))

    policy = api(first, 'workspace/getWorkspacePolicy', {'scope': scope})
    assert 'article' in policy['policy']['rules']['exportTypes'], 'The synthetic workspace must allow article export'
    create_payload = {'scope': scope, 'title': original, 'document': SEARCH['document'](original, original)}
    initial = api(first, 'article/articles/create', create_payload, f'{run}-article')['value']
    fixed_revision = initial['revisionNo']
    target = {'scope': scope, 'articleId': initial['articleId']}
    save = {**target, 'expectedVersion': initial['articleVersion'], 'reason': 'MANUAL_SAVE', 'title': newest,
            'document': SEARCH['document'](newest, newest)}
    latest = api(first, 'article/articles/save', save, f'{run}-later')['value']
    assert latest['revisionNo'] == fixed_revision + 1
    export_request = {'target': target, 'revisionNo': fixed_revision, 'format': 'MARKDOWN'}
    export_key = f'{run}-export'

    with refuse_ready_commit(mysql, target['articleId']) as blocker:
        receipt = api(first, 'article/exports/create', export_request, export_key)
        assert receipt['status'] == 1 and receipt['delivery'] == 0 and receipt['value']['state'] == 'PENDING'
        pending = receipt['value']
        job = pending['id']
        lookup = {'scope': scope, 'id': job}
        wait(lambda: waiting_for_ready(mysql, blocker), 'A did not enter the actual READY update', seconds=20)
        before = export_job(mysql, scope, target['articleId'])
        assert (before['id'], before['state'], before['revision'], before['bytes']) == (job, 'PENDING', fixed_revision, None)
        assert before['sha256'] is None
        (directory / 'stop-a').touch(exist_ok=False)
        wait(lambda: SEARCH['unavailable_port'](first), 'A did not stop while the READY update was gated', seconds=20)

    assert export_job(mysql, scope, target['articleId']) == before
    (directory / 'start-b').touch(exist_ok=False)

    def port_for(name):
        port_file = directory / name
        port = wait(lambda: int(port_file.read_text()) if port_file.is_file() else None,
                    f'{name} was not provided by the process controller', seconds=90)
        assert 0 < port <= 65535
        return port

    second = port_for('instance-b.port')
    assert second != first

    def ready():
        view = successful(post(second, STATUS, lookup, bearer))
        assert view['state'] in ('PENDING', 'READY'), view['state']
        return view if view['state'] == 'READY' else None

    finished = wait(ready, 'B did not finish the original PENDING job', seconds=40)
    assert finished == {**pending, 'state': 'READY'}
    status, headers, binary = EXPORT['download'](second, scope, job, bearer)
    assert status == 200 and original.encode() in binary and newest.encode() not in binary
    assert f'article-r{fixed_revision}.md' in headers['Content-Disposition']
    assert {'private', 'no-store'} <= {value.strip() for value in headers['Cache-Control'].split(',')}
    file_sha = hashlib.sha256(binary).hexdigest()
    after = {**before, 'state': 'READY', 'bytes': len(binary), 'sha256': file_sha}
    assert export_job(mysql, scope, target['articleId']) == after
    current = api(second, 'article/articles/get', target)
    assert current['article']['revisionNo'] == latest['revisionNo'] and newest in json.dumps(current['document'])

    (directory / 'restart-a').touch(exist_ok=False)
    restarted = port_for('restarted-a.port')
    assert restarted != second
    assert successful(post(restarted, STATUS, lookup, bearer)) == finished
    assert EXPORT['download'](restarted, scope, job, bearer) == (status, headers, binary)
    WORKSPACE['verify_replay'](receipt, api(restarted, 'article/exports/create', export_request, export_key))
    assert export_job(mysql, scope, target['articleId']) == after
    return {'old_worker_blocked_before_ready_commit': True, 'pending_after_a_stopped': True,
            'original_job_completed_by_b': True, 'fixed_revision': fixed_revision,
            'current_article_revision': latest['revisionNo'], 'download_sha256': file_sha,
            'download_bytes': len(binary), 'download_headers': headers, 'ready_and_download_equal_after_a_restarted': True,
            'original_receipt_replayed': True, 'persisted_job_count': 1}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', type=int, required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--control', type=Path, required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if not 0 < args.instance_a <= 65535:
        parser.error('需要实例 A 的回环端口')
    if not re.fullmatch(r'arte-s13-export-handoff-[0-9]{14}', args.compose_project):
        parser.error('需要本演练专用的隔离 Compose 项目')
    if not args.control.is_dir() or any(args.control.iterdir()):
        parser.error('需要新建的空进程信号目录')
    bearer = os.environ.get('ARTE_EXPORT_TEST_BEARER')
    if not bearer:
        parser.error('需要在 ARTE_EXPORT_TEST_BEARER 中设置合成空间所有者会话')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    evidence = exercise(args.instance_a, args.compose_project, scope, args.control, bearer)
    args.evidence.write_text(json.dumps(evidence, indent=2) + '\n', encoding='utf-8')
    print('Export takeover, fixed revision and identical cross-node download passed', flush=True)


if __name__ == '__main__':
    main()
