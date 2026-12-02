#!/usr/bin/env python3
"""验证跨实例 SSE 续读、有界分页、Redis 唤醒和撤权。"""

import argparse
from contextlib import contextmanager
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import time
import uuid


def request(port, route, body, bearer, key=None, accept='application/json'):
    headers = {'Content-Type': 'application/json', 'Accept': accept, 'Authorization': f'Bearer {bearer}'}
    if key:
        headers['Idempotency-Key'] = key
    connection = HTTPConnection('127.0.0.1', port, timeout=20)
    try:
        connection.request('POST', '/arte/' + route, json.dumps(body).encode(), headers)
        return connection, connection.getresponse()
    except Exception:
        connection.close()
        raise


def post(port, route, body, bearer, key=None, status=200, accept='application/json'):
    connection, response = request(port, route, body, bearer, key, accept)
    try:
        with response:
            payload = json.load(response)
            assert response.status == status, (route, response.status, payload.get('code'))
            assert payload.get('success') is (status == 200), (route, payload.get('code'))
            return payload['data'] if status == 200 else payload['code']
    finally:
        connection.close()


def frame(response):
    fields = {}
    data = []
    while True:
        line = response.readline()
        assert line, 'SSE closed before the expected frame'
        line = line.decode().rstrip('\r\n')
        if not line:
            if data:
                fields['data'] = json.loads('\n'.join(data))
            if fields:
                return fields
            continue
        key, _, value = line.partition(':')
        if key == 'data':
            data.append(value.lstrip(' '))
        else:
            fields[key or 'comment'] = value.lstrip(' ')


def event_frame(response):
    while True:
        value = frame(response)
        if 'event' in value:
            return value


@contextmanager
def watch(port, body, bearer):
    connection, response = request(port, 'ai/invocation/watchInvocation', body, bearer, accept='text/event-stream')
    try:
        with response:
            assert response.status == 200, ('watch', response.status, response.read())
            assert response.getheader('Content-Type').startswith('text/event-stream')
            assert response.getheader('X-Accel-Buffering') == 'no'
            assert frame(response) == {'comment': 'connected'}
            yield response
    finally:
        connection.close()


def signal(directory, step, seed=None):
    gate = directory / (step + '.request')
    if seed:
        temporary = gate.with_suffix('.tmp')
        temporary.write_text('\n'.join(seed) + '\n')
        temporary.replace(gate)
    else:
        gate.touch(exist_ok=False)
    done = directory / (step + '.done')
    error = directory / 'producer.error'
    deadline = time.monotonic() + 35
    while time.monotonic() < deadline:
        if error.is_file():
            raise AssertionError(f'Producer failed during {step}: {error.read_text()}')
        if done.is_file():
            return
        time.sleep(0.1)
    raise AssertionError(f'Producer did not complete {step}')


def durable(response, invocation_id, sequence):
    value = event_frame(response)
    assert value['event'] == 'invocation' and value['id'] == str(sequence), value
    assert value['data'] == {'executionId': invocation_id, 'sequence': sequence, 'kind': 'OUTPUT', 'text': f'durable-{sequence}'}
    return int(value['id'])


def preview(response, invocation_id, text):
    value = event_frame(response)
    assert value['event'] == 'text-delta' and 'id' not in value, value
    assert value['data'] == {'executionId': invocation_id, 'attemptId': invocation_id + '-attempt',
                             'offset': 0, 'text': text}


def remove_member(port, scope, owner, subject):
    workspace = post(port, 'workspace/getWorkspace', {'scope': scope}, owner)
    members = post(port, 'workspace/listWorkspaceMembers', {'scope': scope, 'current': 1, 'size': 20}, owner)
    member, = [item for item in members['records'] if item['subjectId'] == subject]
    assert member['state'] == 0
    command = {'scope': scope, 'memberId': member['memberId'], 'expectedMemberVersion': member['version'],
               'expectedWorkspaceVersion': workspace['version']}
    receipt = post(port, 'workspace/removeWorkspaceMember', command, owner, key=uuid.uuid4().hex)
    assert receipt['status'] == 1 and receipt['resultVersion'] == member['version'] + 1


def exercise(a, b, scope, owner, member, subject, account, directory):
    invocation_id = 'sse-drill-' + uuid.uuid4().hex
    signal(directory, 'seed', [scope['tenantId'], scope['workspaceId'], subject, account, invocation_id])
    query = {'scope': scope, 'invocationId': invocation_id}

    def page(port, after):
        data = post(port, 'ai/invocation/invocationEvent', {**query, 'afterSequence': after, 'limit': 13}, member)
        assert data['invocationId'] == invocation_id and data['retainedAfterSequence'] == 0
        assert all(item['kind'] == 'OUTPUT' and item['executionId'] == invocation_id for item in data['events'])
        return data

    with watch(a, {**query, 'afterSequence': 0}, member) as stream_a:
        durable(stream_a, invocation_id, 1)
        cursor = durable(stream_a, invocation_id, 2)
        signal(directory, 'local-preview')
        preview(stream_a, invocation_id, 'preview-before-disconnect')
        empty = page(a, cursor)
        assert empty['events'] == [] and empty['nextCursor']['afterSequence'] == cursor

    signal(directory, 'backlog')
    after = cursor
    sequence = []
    pages = 0
    while after < 74:
        data = page(b, after)
        sequences = [item['sequence'] for item in data['events']]
        assert sequences == list(range(after + 1, min(after + 13, 74) + 1))
        assert data['nextCursor'] == {'executionId': invocation_id, 'afterSequence': sequences[-1]}
        after = data['nextCursor']['afterSequence']
        sequence.extend(sequences)
        pages += 1
    assert sequence == list(range(3, 75)) and pages == 6

    with watch(b, {**query, 'afterSequence': cursor}, member) as stream_b:
        for expected in sequence:
            cursor = durable(stream_b, invocation_id, expected)
        signal(directory, 'remote-preview')
        preview(stream_b, invocation_id, 'preview-after-reconnect')
        assert page(b, cursor)['events'] == []

        signal(directory, 'remote-event')
        cursor = durable(stream_b, invocation_id, 75)
        assert [item['sequence'] for item in page(b, 74)['events']] == [75]

        remove_member(a, scope, owner, subject)
        denied_watch = post(b, 'ai/invocation/watchInvocation', {**query, 'afterSequence': cursor}, member,
                            status=403, accept='text/event-stream, application/json')
        denied_replay = post(b, 'ai/invocation/invocationEvent', {**query, 'afterSequence': cursor, 'limit': 13}, member, status=403)
        signal(directory, 'after-revoke')
        revoked = event_frame(stream_b)
        assert revoked['event'] == 'error' and 'id' not in revoked and revoked['data']['httpStatus'] == 403, revoked
        assert stream_b.read() == b'', 'The revoked event stream must close after the error frame'
        assert post(b, 'auth/onlineInfo', {}, member)['userName'] == account

    return {'invocation_id': invocation_id, 'resume_after_sequence': 2, 'rest_pages': pages, 'backlog_events': len(sequence),
            'backlog_matched_sse_exactly': True, 'live_preview_from_a_received_on_b': True,
            'previews_have_no_id_and_do_not_advance_cursor': True, 'live_durable_event_sequence': cursor,
            'revoked_watch_code': denied_watch, 'revoked_replay_code': denied_replay,
            'active_stream_revoked_without_leaking_next_event': True, 'member_session_still_valid': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', required=True, type=int)
    parser.add_argument('--instance-b', required=True, type=int)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--member-subject-id', required=True)
    parser.add_argument('--member-account', required=True)
    parser.add_argument('--control', required=True, type=Path)
    parser.add_argument('--evidence', required=True, type=Path)
    args = parser.parse_args()
    owner = os.environ.get('ARTE_SSE_HANDOFF_OWNER_BEARER')
    member = os.environ.get('ARTE_SSE_HANDOFF_MEMBER_BEARER')
    if not owner or not member or owner == member:
        parser.error('需要不同的合成所有者和成员令牌')
    if args.instance_a == args.instance_b or not 0 < min(args.instance_a, args.instance_b) <= max(args.instance_a, args.instance_b) <= 65535:
        parser.error('需要两个不同的本地实例端口')
    if not args.control.is_dir() or any(args.control.iterdir()):
        parser.error('需要独立且尚未运行过的控制目录')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    result = exercise(args.instance_a, args.instance_b, scope, owner, member, args.member_subject_id, args.member_account, args.control)
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('调用 SSE 跨实例重连、分页和撤权验收通过')


if __name__ == '__main__':
    main()
