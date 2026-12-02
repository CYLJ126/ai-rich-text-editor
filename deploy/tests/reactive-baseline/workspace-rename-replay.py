#!/usr/bin/env python3
"""在本地双实例上验证工作空间改名的断连重放与事务结果。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection, RemoteDisconnected
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import re
import subprocess
from threading import Barrier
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
    output = subprocess.check_output([
        'docker', 'exec', '-i', container, 'sh', '-c',
        'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --batch --skip-column-names --raw -u"$MYSQL_USER" -D "$MYSQL_DATABASE"',
    ], input=query + ';\n', text=True, timeout=20)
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', type=int, required=True, help='第一个实例的本地端口')
    parser.add_argument('--instance-b', type=int, required=True, help='第二个实例的本地端口')
    parser.add_argument('--compose-project', required=True, help='独立测试环境的 Compose 项目名')
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if args.instance_a == args.instance_b or not all(0 < port <= 65535 for port in (args.instance_a, args.instance_b)):
        parser.error('需要两个不同的本地实例端口')
    if not re.fullmatch(r'[a-z0-9][a-z0-9_-]*', args.compose_project):
        parser.error('Compose 项目名无效')
    bearer = os.environ.get('ARTE_WORKSPACE_REPLAY_BEARER')
    if not bearer:
        parser.error('需要在 ARTE_WORKSPACE_REPLAY_BEARER 中提供合成工作空间所有者的登录令牌')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    evidence = exercise(args.instance_a, args.instance_b, isolated_mysql(args.compose_project), scope, bearer)
    args.evidence.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print('工作空间改名双实例重放验证通过')


if __name__ == '__main__':
    main()
