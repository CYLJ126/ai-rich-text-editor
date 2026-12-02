#!/usr/bin/env python3
"""在本地双实例上验证工作空间命令及撤权后的当前读取。"""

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
DIRECTORY = '/arte/workspace/browseAccessibleWorkspaces'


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


def drop_committed_response(upstream, path, body, bearer, key):
    responses = []

    class DropResponse(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            received = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            assert self.path == path and received == body
            assert self.headers['Idempotency-Key'] == key
            responses.append(post(upstream, path, received, bearer, key))
            self.close_connection = True

    with HTTPServer(('127.0.0.1', 0), DropResponse) as relay, ThreadPoolExecutor(max_workers=1) as pool:
        relay.timeout = 45
        request = pool.submit(relay.handle_request)
        try:
            post(relay.server_port, path, body, bearer, key)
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


def isolated_service(project, service):
    listing = subprocess.check_output([
        'docker', 'ps', '-q', '--filter', f'label=com.docker.compose.project={project}',
        '--filter', f'label=com.docker.compose.service={service}',
    ], text=True, timeout=15).splitlines()
    assert len(listing) == 1, f'The Compose project must have exactly one {service} container'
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
    first = drop_committed_response(instance_a, RENAME, body, bearer, key)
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


def outbox_row(container, operation_id):
    query = f"""
        SELECT JSON_OBJECT('eventId', id, 'state', state, 'attempts', attempts,
            'leaseTokenSha256', SHA2(lease_token, 256),
            'availableAt', available_at, 'publishedAt', published_at)
        FROM arte_platform_outbox WHERE event_type='workspace:renamed'
          AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.attributes.operationId'))={sql_value(operation_id)};
    """
    return json.loads(subprocess.check_output(mysql_command(container), input=query, text=True, timeout=15))


def observed_deliveries(container, stream, event_id, operation_id):
    entries = json.loads(subprocess.check_output(
        ['docker', 'exec', container, 'redis-cli', '--json', 'XRANGE', stream, '-', '+'],
        text=True, timeout=15,
    ))
    deliveries = []
    for stream_id, fields in entries:
        attributes = dict(zip(fields[::2], fields[1::2]))
        if attributes['eventId'] == event_id:
            event = json.loads(attributes['event'])
            assert event['id'] == event_id and event['attributes']['operationId'] == operation_id
            deliveries.append((stream_id, event))
    return deliveries


def wait_for_observation(directory, filename, timeout=25):
    deadline = time.monotonic() + timeout
    path = directory / filename
    while time.monotonic() < deadline:
        if path.is_file():
            return json.loads(path.read_text(encoding='utf-8'))
        time.sleep(0.05)
    raise AssertionError(f'Outbox fixture did not reach {filename}')


def exercise_outbox_handoff(instance_a, instance_b, mysql, redis, scope, bearer, directory, stream):
    workspace = successful(post(instance_a, GET, {'scope': scope}, bearer))
    key = f'rename-outbox-{uuid.uuid4().hex}'
    body = {'scope': scope, 'name': key, 'expectedVersion': workspace['version'],
            'description': workspace.get('description')}
    before = snapshot(mysql, scope, key, key)
    first = successful(post(instance_a, RENAME, body, bearer, key))
    try:
        operation_id = first['operationId']
        pending = wait_for_observation(directory, 'a.pending.json')
        event_id = pending['eventId']
        claimed = outbox_row(mysql, operation_id)
        assert claimed['eventId'] == event_id
        assert claimed['state'] == 1 and claimed['attempts'] == 1 and claimed['publishedAt'] is None
        assert claimed['leaseTokenSha256'] == pending['leaseTokenSha256']
        deliveries = observed_deliveries(redis, stream, event_id, operation_id)
        assert len(deliveries) == 1 and not (directory / 'a.ack.json').exists()

        (directory / 'b.claim').touch()
        replacement = wait_for_observation(directory, 'b.ack.json')
        assert replacement['eventId'] == event_id and replacement['acknowledged'] is True
        assert replacement['leaseTokenSha256'] != pending['leaseTokenSha256']
        confirmed = outbox_row(mysql, operation_id)
        assert confirmed['state'] == 2 and confirmed['attempts'] == 2 and confirmed['publishedAt']
        assert confirmed['leaseTokenSha256'] is None and confirmed['availableAt'] is None
    finally:
        (directory / 'a.release').touch()

    stale = wait_for_observation(directory, 'a.ack.json')
    assert stale['eventId'] == event_id and stale['leaseTokenSha256'] == pending['leaseTokenSha256']
    assert stale['acknowledged'] is False
    assert outbox_row(mysql, operation_id) == confirmed
    redelivered = observed_deliveries(redis, stream, event_id, operation_id)
    assert len(redelivered) == 2 and redelivered[0] == deliveries[0]
    assert redelivered[0][0] != redelivered[1][0] and redelivered[0][1] == redelivered[1][1]
    replay = successful(post(instance_b, RENAME, body, bearer, key))
    verify_replay(first, replay)
    after = snapshot(mysql, scope, key, operation_id)
    verify_snapshot(before, after, body)

    next_key = f'{key}-next'
    next_body = {**body, 'name': next_key, 'expectedVersion': first['resultVersion']}
    following = successful(post(instance_b, RENAME, next_body, bearer, next_key))
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        next_event = outbox_row(mysql, following['operationId'])
        if next_event['state'] == 2:
            break
        time.sleep(0.1)
    else:
        raise AssertionError('The publisher did not confirm a subsequent event')
    assert next_event['attempts'] == 1
    assert len(observed_deliveries(redis, stream, next_event['eventId'], following['operationId'])) == 1
    verify_snapshot(after, snapshot(mysql, scope, next_key, following['operationId']), next_body)
    return {
        'redis_deliveries_before_confirmation': 1, 'mysql_claims': confirmed['attempts'],
        'redis_deliveries_after_handoff': len(redelivered), 'same_event_id_and_payload': True,
        'lease_token_replaced': True, 'new_acknowledged': replacement['acknowledged'],
        'stale_acknowledged': stale['acknowledged'], 'final_state': confirmed['state'],
        'remaining_due_rows_for_event': int(confirmed['availableAt'] is not None),
        'business_version_increment': after['workspaceVersion'] - before['workspaceVersion'],
        'receipts': after['receipts'], 'audits': after['audits'] - before['audits'],
        'outbox_rows': after['outbox'] - before['outbox'], 'same_command_receipt': True,
        'next_event_delivered_and_confirmed': True,
    }


def directory_workspaces(port, tenant_id, bearer):
    page = successful(post(port, DIRECTORY, {'tenantId': tenant_id, 'size': 20}, bearer))
    assert page['exhausted'], 'Use an isolated tenant whose workspaces fit on one page'
    assert all(record['scope']['tenantId'] == tenant_id for record in page['records'])
    return {record['scope']['workspaceId'] for record in page['records']}


def membership_snapshot(container, scope, member_id):
    query = f"""
        SELECT JSON_OBJECT('workspaceVersion', w.version, 'workspaceEpoch', w.auth_epoch,
            'memberVersion', m.version, 'memberState', m.state, 'memberGeneration', m.generation,
            'tenantMemberState', tm.state, 'tenantMemberVersion', tm.version)
        FROM arte_platform_workspace w
        JOIN arte_platform_workspace_member m ON m.tenant_id=w.tenant_id AND m.workspace_id=w.id
        JOIN arte_platform_tenant_member tm ON tm.tenant_id=m.tenant_id AND tm.subject_id=m.subject_id
        WHERE w.tenant_id={sql_value(scope['tenantId'])} AND w.id={sql_value(scope['workspaceId'])}
          AND m.id={sql_value(member_id)};
    """
    return json.loads(subprocess.check_output(mysql_command(container), input=query, text=True, timeout=15))


def workspace_member(port, scope, owner, subject):
    members = successful(post(port, '/arte/workspace/listWorkspaceMembers',
                              {'scope': scope, 'current': 1, 'size': 20}, owner))
    target, = [record for record in members['records'] if record['subjectId'] == subject]
    assert target['state'] == 0 and target['role'] == 2
    return target


def remove_member(port, scope, owner, target, workspace_version):
    remove = {'scope': scope, 'memberId': target['memberId'], 'expectedMemberVersion': target['version'],
              'expectedWorkspaceVersion': workspace_version}
    return successful(post(port, '/arte/workspace/removeWorkspaceMember', remove, owner,
                           f'revoke-member-{uuid.uuid4().hex}'))


def exercise_member_revocation(instance_a, instance_b, mysql, scope, control_scope, owner, member_bearer, member_subject):
    query = {'scope': scope}
    control_query = {'scope': control_scope}
    member_workspace = successful(post(instance_b, GET, query, member_bearer))
    control = successful(post(instance_b, GET, control_query, member_bearer))
    assert member_workspace['scope'] == scope and control['scope'] == control_scope
    visible_before = directory_workspaces(instance_b, scope['tenantId'], member_bearer)
    assert {scope['workspaceId'], control_scope['workspaceId']} <= visible_before
    profile = successful(post(instance_b, '/arte/auth/onlineInfo', {}, member_bearer))
    assert profile['userName']

    target = workspace_member(instance_a, scope, owner, member_subject)
    before = membership_snapshot(mysql, scope, target['memberId'])
    assert before['memberState'] == before['tenantMemberState'] == 0
    assert before['memberVersion'] == target['version'] and before['workspaceVersion'] == member_workspace['version']

    receipt = remove_member(instance_a, scope, owner, target, member_workspace['version'])
    denial, payload = post(instance_b, GET, query, member_bearer)
    assert (denial, payload['code']) == (404, 'PLATFORM_NOT_FOUND')
    assert directory_workspaces(instance_b, scope['tenantId'], member_bearer) == visible_before - {scope['workspaceId']}
    assert successful(post(instance_b, GET, control_query, member_bearer)) == control
    assert successful(post(instance_b, '/arte/auth/onlineInfo', {}, member_bearer))['userName'] == profile['userName']

    owner_workspace = successful(post(instance_b, GET, query, owner))
    assert owner_workspace['scope'] == scope and owner_workspace['version'] == before['workspaceVersion'] + 1
    assert scope['workspaceId'] in directory_workspaces(instance_b, scope['tenantId'], owner)
    assert receipt['resultVersion'] == target['version'] + 1 and receipt.get('value') is None
    operation = {'operationId': receipt['operationId']}
    verify_replay(receipt, successful(post(instance_b, RECEIPT, operation, owner)))
    receipt_status, hidden_receipt = post(instance_b, RECEIPT, operation, member_bearer)
    assert (receipt_status, hidden_receipt['code']) == (404, 'PLATFORM_NOT_FOUND')
    assert membership_snapshot(mysql, scope, target['memberId']) == {
        **before, 'workspaceVersion': before['workspaceVersion'] + 1,
        'workspaceEpoch': before['workspaceEpoch'] + 1, 'memberVersion': before['memberVersion'] + 1,
        'memberState': 1,
    }
    return {
        'member_detail_before': 200, 'member_detail_after': denial, 'member_detail_code': payload['code'],
        'member_directory_removed_target': True, 'member_session_preserved': True,
        'member_control_workspace_preserved': True, 'owner_detail_after': 200, 'owner_directory_preserved': True,
        'same_receipt_read_by_owner_from_other_node': True, 'receipt_hidden_from_removed_member': receipt_status,
        'member_state_after': 1, 'member_version_increment': 1, 'member_generation_preserved': True,
        'workspace_version_increment': 1, 'workspace_authorization_epoch_increment': 1,
        'tenant_membership_preserved': True,
    }


def read_cursor_tail(port, query, bearer, cursor, tenant_id):
    listed = []
    seen = set()
    while cursor is not None:
        assert cursor not in seen and len(seen) < 20
        seen.add(cursor)
        page = successful(post(port, DIRECTORY, {**query, 'cursor': cursor}, bearer))
        assert all(record['scope']['tenantId'] == tenant_id for record in page['records'])
        listed.extend(record['scope']['workspaceId'] for record in page['records'])
        cursor = page.get('nextCursor')
        assert bool(page['exhausted']) == (cursor is None)
    return listed


def redis_scalar(container, *arguments):
    return int(subprocess.check_output(['docker', 'exec', container, 'redis-cli', '--raw', *arguments],
                                       text=True, timeout=15))


def exercise_directory_cursor(instance_a, instance_b, redis, scope, owner, member_bearer, member_subject, prefix):
    tenant_id = scope['tenantId']
    target_id = scope['workspaceId']
    query = {'tenantId': tenant_id, 'size': 1}
    baseline = successful(post(instance_a, DIRECTORY, {**query, 'size': 20}, member_bearer))
    assert baseline['exhausted'] and all(row['scope']['tenantId'] == tenant_id for row in baseline['records'])
    ordered = [row['scope']['workspaceId'] for row in baseline['records']]
    assert len(ordered) == len(set(ordered)) == 3 and ordered[1] == target_id

    first = successful(post(instance_a, DIRECTORY, query, member_bearer))
    assert [row['scope']['workspaceId'] for row in first['records']] == ordered[:1]
    assert not first['exhausted']
    cursor = first['nextCursor']
    assert str(uuid.UUID(cursor)) == cursor
    cursor_key = prefix + cursor
    assert redis_scalar(redis, 'PTTL', cursor_key) > 0
    assert read_cursor_tail(instance_b, query, member_bearer, cursor, tenant_id) == ordered[1:]

    resume = {**query, 'cursor': cursor}
    wrong_actor, actor_payload = post(instance_b, DIRECTORY, resume, owner)
    changed_query, query_payload = post(instance_b, DIRECTORY, {**resume, 'search': 'Other condition'}, member_bearer)
    assert (wrong_actor, actor_payload['code']) == (400, 'PLATFORM_INVALID_ARGUMENT')
    assert (changed_query, query_payload['code']) == (400, 'PLATFORM_INVALID_ARGUMENT')

    target = workspace_member(instance_a, scope, owner, member_subject)
    version = successful(post(instance_a, GET, {'scope': scope}, owner))['version']
    removed = remove_member(instance_a, scope, owner, target, version)
    assert removed['status'] == 1 and removed['delivery'] == 0
    assert read_cursor_tail(instance_b, query, member_bearer, cursor, tenant_id) == ordered[2:]
    assert scope['workspaceId'] in directory_workspaces(instance_b, tenant_id, owner)

    assert redis_scalar(redis, 'PEXPIRE', cursor_key, '1') == 1
    deadline = time.monotonic() + 3
    while redis_scalar(redis, 'EXISTS', cursor_key):
        assert time.monotonic() < deadline, 'The isolated cursor key did not expire'
        time.sleep(0.05)
    expired, expired_payload = post(instance_b, DIRECTORY, resume, member_bearer)
    assert (expired, expired_payload['code']) == (410, 'PLATFORM_CURSOR_EXPIRED')
    assert directory_workspaces(instance_b, tenant_id, member_bearer) == {ordered[0], ordered[2]}
    return {
        'redis_ttl_present': True, 'first_page_on_a': 1, 'normal_tail_on_b': 2,
        'same_order_without_duplicates_or_omissions': True,
        'wrong_subject_status': wrong_actor, 'changed_query_status': changed_query,
        'tail_after_revocation_on_b': 1, 'revoked_workspace_omitted': True,
        'other_workspaces_preserved': True, 'owner_visibility_preserved': True,
        'redis_key_expired': True, 'expired_cursor_status': expired, 'fresh_directory_usable': True,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', type=int, required=True, help='第一个实例的本地端口')
    parser.add_argument('--instance-b', type=int, required=True, help='第二个实例的本地端口')
    parser.add_argument('--compose-project', required=True, help='独立测试环境的 Compose 项目名')
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--scenario', choices=('replay', 'version-conflict', 'outbox-handoff', 'member-revocation',
                                               'directory-cursor'),
                        default='replay')
    parser.add_argument('--outbox-gate', type=Path, help='两个验收实例共用的空信号目录')
    parser.add_argument('--redis-stream', default='arte:platform:events')
    parser.add_argument('--member-subject-id', help='待移除的合成成员主体 ID')
    parser.add_argument('--control-workspace-id', help='该成员在同一租户内可读的对照空间 ID')
    parser.add_argument('--redis-cursor-prefix', default='arte:platform:cursor:v3:')
    args = parser.parse_args()
    if args.instance_a == args.instance_b or not all(0 < port <= 65535 for port in (args.instance_a, args.instance_b)):
        parser.error('需要两个不同的本地实例端口')
    if not re.fullmatch(r'[a-z0-9][a-z0-9_-]*', args.compose_project):
        parser.error('Compose 项目名无效')
    bearer = os.environ.get('ARTE_WORKSPACE_REPLAY_BEARER')
    if not bearer:
        parser.error('需要在 ARTE_WORKSPACE_REPLAY_BEARER 中提供合成工作空间所有者的登录令牌')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    container = isolated_service(args.compose_project, 'mysql')
    if args.scenario == 'version-conflict':
        other_bearer = os.environ.get('ARTE_WORKSPACE_COMPETING_BEARER')
        if not other_bearer or other_bearer == bearer:
            parser.error('版本竞争需要在 ARTE_WORKSPACE_COMPETING_BEARER 中提供另一名合成管理员的令牌')
        evidence = exercise_version_conflict(args.instance_a, args.instance_b, container, scope, bearer, other_bearer)
    elif args.scenario == 'outbox-handoff':
        if args.outbox_gate is None or not args.outbox_gate.is_dir() or any(args.outbox_gate.iterdir()):
            parser.error('Outbox 接管需要在 --outbox-gate 中指定验收实例共用的空目录')
        redis = isolated_service(args.compose_project, 'redis')
        evidence = exercise_outbox_handoff(args.instance_a, args.instance_b, container, redis, scope, bearer,
                                           args.outbox_gate, args.redis_stream)
    elif args.scenario == 'member-revocation':
        member_bearer = os.environ.get('ARTE_WORKSPACE_MEMBER_BEARER')
        if not member_bearer or member_bearer == bearer:
            parser.error('成员撤权需要在 ARTE_WORKSPACE_MEMBER_BEARER 中提供另一名合成成员的令牌')
        if not args.member_subject_id or not args.control_workspace_id or args.control_workspace_id == args.workspace_id:
            parser.error('成员撤权需要待移除的主体 ID 和同租户的另一个可读工作空间 ID')
        control_scope = {'tenantId': args.tenant_id, 'workspaceId': args.control_workspace_id}
        evidence = exercise_member_revocation(args.instance_a, args.instance_b, container, scope, control_scope,
                                              bearer, member_bearer, args.member_subject_id)
    elif args.scenario == 'directory-cursor':
        member_bearer = os.environ.get('ARTE_WORKSPACE_MEMBER_BEARER')
        if not member_bearer or member_bearer == bearer or not args.member_subject_id:
            parser.error('目录续页需要提供合成成员主体 ID 和其 ARTE_WORKSPACE_MEMBER_BEARER 令牌')
        redis = isolated_service(args.compose_project, 'redis')
        evidence = exercise_directory_cursor(args.instance_a, args.instance_b, redis, scope, bearer,
                                             member_bearer, args.member_subject_id, args.redis_cursor_prefix)
    else:
        evidence = exercise(args.instance_a, args.instance_b, container, scope, bearer)
    args.evidence.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(f'工作空间双实例验收通过 ({args.scenario})')


if __name__ == '__main__':
    main()
