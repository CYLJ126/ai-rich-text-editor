#!/usr/bin/env python3
"""在本地双实例上验证工作空间改名的重放和版本竞争。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.client import HTTPConnection, RemoteDisconnected
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import re
import selectors
import subprocess
from threading import Barrier
import time
import uuid


RENAME = '/arte/workspace/renameWorkspace'
GET = '/arte/workspace/getWorkspace'
RECEIPT = '/arte/workspace/getWorkspaceCommandReceipt'


def post(port, path, body, bearer, key=None):
    headers = {'Content-Type': 'application/json', 'Authorization': f'Bearer {bearer}'}
    if key is not None:
        headers['Idempotency-Key'] = key
    connection = HTTPConnection('127.0.0.1', port, timeout=45)
    try:
        connection.request('POST', path, json.dumps(body).encode(), headers)
        with connection.getresponse() as response:
            return response.status, json.load(response)
    finally:
        connection.close()


def drop_rename_response(upstream, body, bearer, key):
    responses = []

    class DropResponse(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            received = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            assert self.path == RENAME and received == body
            assert self.headers['Idempotency-Key'] == key
            responses.append(post(upstream, RENAME, received, bearer, key))
            self.close_connection = True

    with HTTPServer(('127.0.0.1', 0), DropResponse) as relay, ThreadPoolExecutor(max_workers=1) as pool:
        relay.timeout = 45
        request = pool.submit(relay.handle_request)
        try:
            post(relay.server_port, RENAME, body, bearer, key)
        except RemoteDisconnected:
            pass
        else:
            raise AssertionError('The client unexpectedly received a response')
        request.result(timeout=45)
    assert len(responses) == 1, 'The relay did not capture the complete upstream response'
    return successful(responses[0])


def successful(response):
    status, payload = response
    assert status == 200 and payload.get('success'), (status, payload.get('code'))
    return payload['data']


def verify_replay(first, replay):
    assert first['status'] == 1 and first['delivery'] == 0 and replay['delivery'] == 1
    fields = ('operationId', 'status', 'resultVersion', 'acceptedAt', 'completedAt', 'value')
    assert all(first[field] == replay[field] for field in fields)


def sql_value(value):
    return f"CONVERT(X'{value.encode().hex()}' USING utf8mb4)"


def isolated_mysql(project):
    listing = subprocess.check_output([
        'docker', 'ps', '-q', '--filter', f'label=com.docker.compose.project={project}',
        '--filter', 'label=com.docker.compose.service=mysql',
    ], text=True, timeout=15).splitlines()
    assert len(listing) == 1, 'The Compose project must have exactly one MySQL container'
    return listing[0]


def mysql_command(container, admin=False):
    credentials = 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot' if admin else (
        'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u"$MYSQL_USER"'
    )
    return ['docker', 'exec', '-i', container, 'sh', '-c', credentials
            + ' --batch --skip-column-names --raw --unbuffered -D "$MYSQL_DATABASE"']


def snapshot(container, scope, operation_key, operation_id):
    tenant = sql_value(scope['tenantId'])
    workspace = sql_value(scope['workspaceId'])
    operation = sql_value(operation_id)
    key = sql_value(operation_key)
    query = f"""
        SELECT JSON_OBJECT(
            'workspaceVersion', w.version, 'workspaceName', w.name,
            'receipts', (SELECT COUNT(*) FROM arte_platform_command c
                WHERE c.tenant_id=w.tenant_id AND c.workspace_id=w.id
                  AND c.operation_key={key} AND c.command_type='workspace:rename'),
            'matchingReceipt', (SELECT COUNT(*) FROM arte_platform_command c
                WHERE c.operation_id={operation} AND c.operation_key={key}
                  AND c.command_type='workspace:rename' AND c.tenant_id=w.tenant_id AND c.workspace_id=w.id),
            'audits', (SELECT COUNT(*) FROM arte_platform_audit a
                WHERE a.tenant_id=w.tenant_id AND a.workspace_id=w.id AND a.action='workspace:renamed'),
            'matchingAudit', (SELECT COUNT(*) FROM arte_platform_audit a
                JOIN arte_platform_command c ON c.operation_id=a.operation_id AND c.actor_id=a.actor_subject_id
                WHERE a.tenant_id=w.tenant_id AND a.workspace_id=w.id
                  AND a.action='workspace:renamed' AND a.operation_id={operation}),
            'outbox', (SELECT COUNT(*) FROM arte_platform_outbox o
                WHERE o.event_type='workspace:renamed'
                  AND JSON_UNQUOTE(JSON_EXTRACT(o.event, '$.scope.tenantId'))=w.tenant_id
                  AND JSON_UNQUOTE(JSON_EXTRACT(o.event, '$.scope.workspaceId'))=w.id),
            'matchingOutbox', (SELECT COUNT(*) FROM arte_platform_outbox o
                WHERE o.event_type='workspace:renamed'
                  AND JSON_UNQUOTE(JSON_EXTRACT(o.event, '$.scope.tenantId'))=w.tenant_id
                  AND JSON_UNQUOTE(JSON_EXTRACT(o.event, '$.scope.workspaceId'))=w.id
                  AND JSON_UNQUOTE(JSON_EXTRACT(o.event, '$.attributes.operationId'))={operation}
                  AND JSON_EXTRACT(o.event, '$.version')=w.version))
        FROM arte_platform_workspace w WHERE w.tenant_id={tenant} AND w.id={workspace}
    """
    # SQL 通过标准输入传入，口令由隔离容器自己的运行环境提供。
    output = subprocess.check_output(mysql_command(container), input=query + ';\n', text=True, timeout=20)
    return json.loads(output)


def verify_snapshot(before, after, body):
    assert after['workspaceName'] == body['name']
    assert before['workspaceVersion'] == body['expectedVersion']
    assert after['workspaceVersion'] == body['expectedVersion'] + 1
    for field in ('receipts', 'matchingReceipt', 'matchingAudit', 'matchingOutbox'):
        assert after[field] == 1, (field, after[field])
    for field in ('audits', 'outbox'):
        assert after[field] == before[field] + 1, (field, before[field], after[field])


def exercise(instance_a, instance_b, container, scope, bearer):
    workspace = successful(post(instance_a, GET, {'scope': scope}, bearer))
    suffix = uuid.uuid4().hex
    key = f'rename-lost-{suffix}'
    body = {'scope': scope, 'name': f'Rename recovery {suffix}', 'expectedVersion': workspace['version'],
            'description': workspace.get('description')}
    before = snapshot(container, scope, key, key)
    assert before['receipts'] == 0
    first = drop_rename_response(instance_a, body, bearer, key)
    assert first['resultVersion'] == workspace['version'] + 1
    after = snapshot(container, scope, key, first['operationId'])
    verify_snapshot(before, after, body)

    replay = successful(post(instance_b, RENAME, body, bearer, key))
    verify_replay(first, replay)
    verify_replay(first, successful(post(instance_b, RECEIPT, {'operationId': first['operationId']}, bearer)))
    conflict_status, conflict = post(instance_b, RENAME, {**body, 'name': f'Different {suffix}'}, bearer, key)
    assert (conflict_status, conflict['code']) == (409, 'PLATFORM_IDEMPOTENCY_CONFLICT')
    assert snapshot(container, scope, key, first['operationId']) == after

    key = f'rename-concurrent-{suffix}'
    concurrent_body = {**body, 'name': f'Concurrent rename {suffix}', 'expectedVersion': first['resultVersion']}
    barrier = Barrier(2, timeout=10)

    def rename(port):
        barrier.wait()
        return successful(post(port, RENAME, concurrent_body, bearer, key))

    with ThreadPoolExecutor(max_workers=2) as pool:
        requests = [pool.submit(rename, port) for port in (instance_a, instance_b)]
        applied, repeated = sorted((request.result() for request in requests), key=lambda receipt: receipt['delivery'])
    verify_replay(applied, repeated)
    assert applied['resultVersion'] == concurrent_body['expectedVersion'] + 1
    final = snapshot(container, scope, key, applied['operationId'])
    verify_snapshot(after, final, concurrent_body)
    return {
        'response_lost': {'upstream_status': 200, 'client_received_response': False, 'durable_before_retry': True,
                          'version_increment': 1, 'receipts': 1, 'audits': 1, 'outbox_rows': 1},
        'cross_instance_replay': {'same_receipt': True, 'receipt_readback': True, 'different_body_status': conflict_status},
        'concurrent_same_key': {'requests': 2, 'applied': 1, 'replayed': 1, 'version_increment': 1,
                                'receipts': 1, 'audits': 1, 'outbox_rows': 1},
    }


@contextmanager
def lock_tenant(container, tenant_id):
    with subprocess.Popen(mysql_command(container), stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, text=True) as session:
        try:
            session.stdin.write('SET SESSION wait_timeout=20; SET SESSION innodb_lock_wait_timeout=5;\n'
                                'START TRANSACTION;\n'
                                f'SELECT CONNECTION_ID() FROM arte_platform_tenant WHERE id={sql_value(tenant_id)} FOR UPDATE;\n')
            session.stdin.flush()
            with selectors.DefaultSelector() as ready:
                ready.register(session.stdout, selectors.EVENT_READ)
                assert ready.select(timeout=8), 'The fixture could not lock the tenant row'
                connection_id = int(session.stdout.readline().strip())
            yield connection_id
        finally:
            try:
                session.communicate('ROLLBACK;\n', timeout=5)
            except subprocess.TimeoutExpired:
                session.kill()
                session.communicate()
    assert session.returncode == 0


def observe_tenant_waits(container, blocker_id):
    query = f"""
        SELECT COUNT(DISTINCT w.REQUESTING_THREAD_ID)
        FROM performance_schema.data_lock_waits w
        JOIN performance_schema.threads b ON b.THREAD_ID=w.BLOCKING_THREAD_ID
        JOIN performance_schema.data_locks l
          ON l.ENGINE=w.ENGINE AND l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
        WHERE b.PROCESSLIST_ID={blocker_id} AND l.OBJECT_SCHEMA=DATABASE()
          AND l.OBJECT_NAME='arte_platform_tenant' AND l.INDEX_NAME='PRIMARY' AND l.LOCK_STATUS='WAITING';
    """
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        output = subprocess.check_output(mysql_command(container, admin=True), input=query, text=True, timeout=5)
        if int(output) == 2:
            return 2
        time.sleep(0.1)
    raise AssertionError('Two transactions did not wait on the fixture tenant row')


def exercise_version_conflict(instance_a, instance_b, container, scope, bearer, other_bearer):
    workspace = successful(post(instance_a, GET, {'scope': scope}, bearer))
    assert successful(post(instance_b, GET, {'scope': scope}, other_bearer))['version'] == workspace['version']
    prefix = f'rename-version-{uuid.uuid4().hex}'
    bodies = [{'scope': scope, 'name': f'{prefix}-{label}', 'expectedVersion': workspace['version'],
                'description': workspace.get('description')} for label in ('a', 'b')]
    keys = [f'{prefix}-{label}' for label in ('a', 'b')]
    before = snapshot(container, scope, keys[0], keys[0])
    assert before['receipts'] == 0
    with ThreadPoolExecutor(max_workers=2) as pool:
        with lock_tenant(container, scope['tenantId']) as blocker:
            pending = [pool.submit(post, port, RENAME, body, token, key)
                       for port, body, token, key in zip((instance_a, instance_b), bodies, (bearer, other_bearer), keys)]
            waiting = observe_tenant_waits(container, blocker)
        responses = [call.result() for call in pending]
    assert sorted(status for status, _ in responses) == [200, 409]
    winner = 0 if responses[0][0] == 200 else 1
    loser = 1 - winner
    receipt = successful(responses[winner])
    assert receipt['delivery'] == 0 and receipt['status'] == 1
    assert receipt['resultVersion'] == workspace['version'] + 1
    assert responses[loser][1]['code'] == 'PLATFORM_VERSION_CONFLICT'
    after = snapshot(container, scope, keys[winner], receipt['operationId'])
    verify_snapshot(before, after, bodies[winner])
    rejected = snapshot(container, scope, keys[loser], keys[loser])
    assert rejected['receipts'] == 0
    assert all(rejected[field] == after[field] for field in ('workspaceVersion', 'workspaceName', 'audits', 'outbox'))

    retry = {**bodies[loser], 'expectedVersion': receipt['resultVersion']}
    retry_port = (instance_a, instance_b)[winner]
    retry_bearer = (bearer, other_bearer)[loser]
    retried = successful(post(retry_port, RENAME, retry, retry_bearer, keys[loser]))
    assert retried['status'] == 1 and retried['delivery'] == 0
    assert retried['resultVersion'] == receipt['resultVersion'] + 1
    assert retried['operationId'] != receipt['operationId']
    verify_snapshot(after, snapshot(container, scope, keys[loser], retried['operationId']), retry)
    return {
        'observed_tenant_row_waiters': waiting, 'applied_status': 200, 'rejected_status': 409,
        'rejected_code': responses[loser][1]['code'], 'rejected_receipts': rejected['receipts'],
        'committed_version_increment': after['workspaceVersion'] - before['workspaceVersion'],
        'committed_audits': after['audits'] - before['audits'], 'committed_outbox_rows': after['outbox'] - before['outbox'],
        'loser_retried_with_current_version_and_original_key': True,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', type=int, required=True, help='第一个实例的本地端口')
    parser.add_argument('--instance-b', type=int, required=True, help='第二个实例的本地端口')
    parser.add_argument('--compose-project', required=True, help='独立测试环境的 Compose 项目名')
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--scenario', choices=('replay', 'version-conflict'), default='replay')
    args = parser.parse_args()
    if args.instance_a == args.instance_b or not all(0 < port <= 65535 for port in (args.instance_a, args.instance_b)):
        parser.error('需要两个不同的本地实例端口')
    if not re.fullmatch(r'[a-z0-9][a-z0-9_-]*', args.compose_project):
        parser.error('Compose 项目名无效')
    bearer = os.environ.get('ARTE_WORKSPACE_REPLAY_BEARER')
    if not bearer:
        parser.error('需要在 ARTE_WORKSPACE_REPLAY_BEARER 中提供合成工作空间所有者的登录令牌')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    container = isolated_mysql(args.compose_project)
    if args.scenario == 'version-conflict':
        other_bearer = os.environ.get('ARTE_WORKSPACE_COMPETING_BEARER')
        if not other_bearer or other_bearer == bearer:
            parser.error('版本竞争需要在 ARTE_WORKSPACE_COMPETING_BEARER 中提供另一名合成管理员的令牌')
        evidence = exercise_version_conflict(args.instance_a, args.instance_b, container, scope, bearer, other_bearer)
    else:
        evidence = exercise(args.instance_a, args.instance_b, container, scope, bearer)
    args.evidence.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(f'工作空间改名双实例验收通过 ({args.scenario})')


if __name__ == '__main__':
    main()
