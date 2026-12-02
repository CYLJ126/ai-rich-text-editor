#!/usr/bin/env python3
"""验收附件外部对象已写入、数据库未确认时的跨实例恢复。"""

import argparse
import hashlib
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import socket
import subprocess
import time
from urllib.parse import urlencode
import uuid


def exchange(port, route, bearer, method='POST', body=None, key=None, params=None):
    headers = {'Authorization': f'Bearer {bearer}'}
    if isinstance(body, dict):
        headers['Content-Type'] = 'application/json'
        body = json.dumps(body).encode()
    elif isinstance(body, bytes):
        headers['Content-Type'] = 'application/octet-stream'
    if key:
        headers['Idempotency-Key'] = key
    path = '/arte/article/attachments/' + route
    if params:
        path += '?' + urlencode(params)
    connection = HTTPConnection('127.0.0.1', port, timeout=30)
    try:
        connection.request(method, path, body, headers)
        with connection.getresponse() as response:
            return response.status, response.read()
    finally:
        connection.close()


def receipt(result, delivery=0):
    status, body = result
    response = json.loads(body)
    assert status == 200 and response.get('success'), (status, response.get('code'))
    value = response['data']
    assert value['status'] == 1 and value['delivery'] == delivery
    return value


def wait_until(check, seconds, description):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        observed = check()
        if observed:
            return observed
        time.sleep(0.5)
    raise AssertionError(description)


def stopped(port):
    try:
        with socket.create_connection(('127.0.0.1', port), timeout=0.5):
            return False
    except ConnectionRefusedError:
        return True


def isolated_mysql(project):
    matches = subprocess.check_output(['docker', 'ps', '-q', '--filter', f'label=com.docker.compose.project={project}',
                                       '--filter', 'label=com.docker.compose.service=mysql'], text=True, timeout=15).splitlines()
    assert len(matches) == 1, 'Expected exactly one isolated MySQL service'
    return matches[0]


def sql_value(text):
    return f"CONVERT(X'{text.encode().hex()}' USING utf8mb4)"


def database(mysql, query):
    command = ['docker', 'exec', '-i', mysql, 'sh', '-c',
               'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u"$MYSQL_USER" --batch --skip-column-names --raw -D "$MYSQL_DATABASE"']
    return subprocess.check_output(command, input=query, text=True, timeout=15).strip()


def snapshot(mysql, scope, attachment_id):
    query = f"""
        SELECT JSON_OBJECT('state', state, 'storage', storage_state, 'version', version,
                           'sizeInMySql', OCTET_LENGTH(payload), 'digest', digest, 'retryAt', storage_retry_at)
        FROM arte_article_attachment
        WHERE id={sql_value(attachment_id)} AND tenant_id={sql_value(scope['tenantId'])}
          AND workspace_id={sql_value(scope['workspaceId'])};
    """
    return json.loads(database(mysql, query))


def make_due(mysql, attachment_id, state):
    # Advance only the isolated fixture's task after checking it was durably scheduled.
    database(mysql, f"""UPDATE arte_article_attachment SET storage_retry_at=NULL
        WHERE id={sql_value(attachment_id)} AND storage_state={sql_value(state)};""")


def recorded(directory, marker):
    log = directory / marker
    return log.read_text().splitlines() if log.is_file() else []


def exercise(a, scope, token, directory, mysql):
    key = uuid.uuid4().hex
    payload = ('attachment handoff ' + key).encode()
    digest = hashlib.sha256(payload).hexdigest()
    manifest = {'scope': scope, 'name': 'handoff.bin', 'mediaType': 'application/octet-stream',
                'size': len(payload), 'digest': digest}
    upload = receipt(exchange(a, 'createUpload', token, body=manifest, key=key + '-ticket'))['value']
    attachment_id = upload['id']
    params = {**scope, 'id': attachment_id}
    complete = receipt(exchange(a, 'completeUpload', token, body=payload, key=key + '-ready', params=params))
    assert complete['value']['state'] == 'READY' and complete['value']['version'] == 1

    file_name = hashlib.sha256(attachment_id.encode()).hexdigest()
    object_key = 'arte-article/v1/' + file_name
    stored = directory / 'objects' / file_name
    state = lambda: snapshot(mysql, scope, attachment_id)

    def calls(marker):
        return recorded(directory, marker)

    wait_until(lambda: calls('a.write') == [object_key], 40, 'A did not reach object write after committing its claim')
    assert stored.read_bytes() == payload
    assert state() == {'state': 'READY', 'storage': 'PENDING', 'version': 1,
                       'sizeInMySql': len(payload), 'digest': digest, 'retryAt': None}
    attachment = sql_value(attachment_id)
    lock = f"""START TRANSACTION;
        SELECT id FROM arte_article_attachment WHERE id={attachment} FOR UPDATE NOWAIT;
        COMMIT;"""
    assert database(mysql, lock) == attachment_id, 'Object I/O retained the attachment row lock'
    lease = f"FROM arte_article_attachment_storage_lease WHERE attachment_id={attachment}"
    claim = database(mysql, f"SELECT token {lease};")
    assert claim
    (directory / 'stop-a').touch(exist_ok=False)
    wait_until(lambda: stopped(a), 20, 'Expected A to be terminated before B starts')
    port_file = directory / 'instance-b.port'
    b = wait_until(lambda: int(port_file.read_text()) if port_file.is_file() else None,
                   130, 'Controller did not start instance B')
    assert 0 < b <= 65535 and b != a and stopped(a)
    assert database(mysql, f"SELECT token {lease};") == claim and not calls('b.write')
    database(mysql, f"""UPDATE arte_article_attachment_storage_lease SET lease_until='2000-01-01'
        WHERE attachment_id={attachment} AND token={sql_value(claim)};""")

    def is_storage(name):
        current = state()
        return current if current['storage'] == name else None

    migrated = wait_until(lambda: is_storage('EXTERNAL'), 55, 'B did not confirm the existing object key')
    assert migrated == {'state': 'READY', 'storage': 'EXTERNAL', 'version': 1,
                        'sizeInMySql': None, 'digest': digest, 'retryAt': None}
    assert database(mysql, f"SELECT COUNT(*) {lease};") == '0'
    assert calls('b.write') == [object_key] and list(stored.parent.iterdir()) == [stored]
    assert exchange(b, 'read', token, method='GET', params=params) == (200, payload)
    replay = receipt(exchange(b, 'completeUpload', token, body=payload, key=key + '-ready', params=params), delivery=1)
    for field in ('operationId', 'status', 'resultVersion', 'acceptedAt', 'completedAt', 'value'):
        assert replay[field] == complete[field], field

    retired = receipt(exchange(b, 'retire', token, body={'scope': scope, 'id': attachment_id, 'expectedVersion': 1},
                               key=key + '-retire'))
    assert retired['value']['state'] == 'RETIRED' and retired['value']['version'] == 2
    queued = state()
    assert queued['storage'] == 'DELETE_PENDING' and queued['retryAt']
    assert exchange(b, 'read', token, method='GET', params=params)[0] == 404
    make_due(mysql, attachment_id, 'DELETE_PENDING')

    def rescheduled():
        if calls('b.delete-failed') != [object_key]:
            return False
        failed = state()
        return failed['storage'] == 'DELETE_PENDING' and failed['retryAt']

    wait_until(rescheduled, 45, 'B did not persist retry after the first delete error')
    assert stored.read_bytes() == payload and not calls('b.delete')
    make_due(mysql, attachment_id, 'DELETE_PENDING')
    wait_until(lambda: is_storage('LOCAL'), 100, 'B did not finish deleting the retired object')
    assert state() == {'state': 'RETIRED', 'storage': 'LOCAL', 'version': 2,
                       'sizeInMySql': None, 'digest': digest, 'retryAt': None}
    assert calls('b.delete') == [object_key] and not list(stored.parent.iterdir())
    assert exchange(b, 'read', token, method='GET', params=params)[0] == 404
    multipart = exercise_parts(b, scope, token, directory, mysql)
    return {'a_wrote_before_database_confirmation': True, 'b_confirmed_same_object_key': True,
            'independent_row_lock_acquired_while_a_was_in_object_io': True, 'expired_claim_taken_over': True,
            'object_write_calls': {'a': 1, 'b': 1}, 'stored_object_count_after_handoff': 1,
            'digest_verified_on_b_download': True, 'original_completion_receipt_replayed': True,
            'delete_failure_rescheduled': True, 'removed_objects': 1, 'final_attachment_version': 2,
            'multipart': multipart}


def exercise_parts(port, scope, token, directory, mysql):
    key = uuid.uuid4().hex
    payload = b'a' * (4 * 1024 * 1024) + b'b' * (4 * 1024 * 1024) + b'tail-07'
    manifest = {'scope': scope, 'name': 'parts.bin', 'mediaType': 'application/octet-stream',
                'size': len(payload), 'digest': hashlib.sha256(payload).hexdigest()}
    ticket = receipt(exchange(port, 'createUpload', token, body=manifest, key=key + '-ticket'))['value']
    attachment_id = ticket['id']
    params = {**scope, 'id': attachment_id}
    keys = ['arte-article/v1/' + hashlib.sha256(f'{attachment_id}/part/{part}'.encode()).hexdigest()
            for part in range(3)]
    (directory / 'b.fail-read-once').write_text(keys[1])
    ready = receipt(exchange(port, 'completeUpload', token, body=payload, key=key + '-ready', params=params))
    assert ready['value']['state'] == 'READY'

    def state():
        return snapshot(mysql, scope, attachment_id)

    def progress():
        current = state()
        return current['storage'] == 'PENDING_PARTS' and current['retryAt'] and (
            recorded(directory, 'b.read-failed') == [keys[1]])

    wait_until(progress, 65, 'Failed readback did not preserve pending multipart state and retry time')
    part_rows = f"FROM arte_article_attachment_part WHERE attachment_id={sql_value(attachment_id)}"
    assert database(mysql, f"SELECT CONCAT(COUNT(*), ':', COUNT(payload)) {part_rows};") == '3:2'
    make_due(mysql, attachment_id, 'PENDING_PARTS')
    wait_until(lambda: state()['storage'] == 'EXTERNAL_PARTS', 65, 'Multipart task did not resume')
    writes = recorded(directory, 'b.write')
    assert [writes.count(part) for part in keys] == [1, 2, 1]
    assert database(mysql, f"SELECT CONCAT(COUNT(*), ':', COUNT(payload)) {part_rows};") == '3:0'
    assert exchange(port, 'read', token, method='GET', params=params) == (200, payload)

    retired = receipt(exchange(port, 'retire', token, key=key + '-retire',
                               body={'id': attachment_id, 'scope': scope, 'expectedVersion': ready['value']['version']}))
    assert retired['value']['state'] == 'RETIRED' and state()['storage'] == 'DELETE_PARTS'
    make_due(mysql, attachment_id, 'DELETE_PARTS')
    wait_until(lambda: state()['storage'] == 'LOCAL', 65, 'Multipart retirement did not delete its objects')
    assert all(recorded(directory, 'b.delete').count(part) == 1 for part in keys)
    assert not list((directory / 'objects').iterdir())
    assert exchange(port, 'read', token, method='GET', params=params)[0] == 404
    return {'parts': 3, 'writes_per_part': [1, 2, 1], 'confirmed_parts_not_repeated': True,
            'byte_exact_readback': True, 'all_objects_removed': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', required=True, type=int)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--control', required=True, type=Path)
    parser.add_argument('--evidence', required=True, type=Path)
    args = parser.parse_args()
    token = os.environ.get('ARTE_ATTACHMENT_HANDOFF_BEARER')
    if not token or not 0 < args.instance_a <= 65535:
        parser.error('需要实例 A 的本地端口以及 ARTE_ATTACHMENT_HANDOFF_BEARER 中的合成用户令牌')
    objects = args.control / 'objects'
    if not objects.is_dir() or list(args.control.iterdir()) != [objects]:
        parser.error('控制目录只能包含一个新建的空 objects 目录')
    if any(objects.iterdir()):
        parser.error('objects 目录必须为空')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    result = exercise(args.instance_a, scope, token, args.control, isolated_mysql(args.compose_project))
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('文章附件对象跨实例恢复验收通过')


if __name__ == '__main__':
    main()
