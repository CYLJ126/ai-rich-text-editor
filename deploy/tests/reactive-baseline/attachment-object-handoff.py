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


def snapshot(mysql, scope, attachment_id):
    def sql_value(text):
        return f"CONVERT(X'{text.encode().hex()}' USING utf8mb4)"

    query = f"""
        SELECT JSON_OBJECT('state', state, 'storage', storage_state, 'version', version,
                           'sizeInMySql', OCTET_LENGTH(payload), 'digest', digest, 'retryAt', storage_retry_at)
        FROM arte_article_attachment
        WHERE id={sql_value(attachment_id)} AND tenant_id={sql_value(scope['tenantId'])}
          AND workspace_id={sql_value(scope['workspaceId'])};
    """
    command = ['docker', 'exec', '-i', mysql, 'sh', '-c',
               'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u"$MYSQL_USER" --batch --skip-column-names --raw -D "$MYSQL_DATABASE"']
    return json.loads(subprocess.check_output(command, input=query, text=True, timeout=15))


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
        log = directory / marker
        return log.read_text().splitlines() if log.is_file() else []

    wait_until(lambda: calls('a.write') == [object_key], 40, 'A did not reach object write before SQL confirmation')
    assert stored.read_bytes() == payload
    assert state() == {'state': 'READY', 'storage': 'PENDING', 'version': 1,
                       'sizeInMySql': len(payload), 'digest': digest, 'retryAt': None}
    (directory / 'stop-a').touch(exist_ok=False)
    wait_until(lambda: stopped(a), 20, 'Expected A to be terminated before B starts')
    port_file = directory / 'instance-b.port'
    b = wait_until(lambda: int(port_file.read_text()) if port_file.is_file() else None,
                   130, 'Controller did not start instance B')
    assert 0 < b <= 65535 and b != a and stopped(a)

    def is_storage(name):
        current = state()
        return current if current['storage'] == name else None

    migrated = wait_until(lambda: is_storage('EXTERNAL'), 55, 'B did not confirm the existing object key')
    assert migrated == {'state': 'READY', 'storage': 'EXTERNAL', 'version': 1,
                        'sizeInMySql': None, 'digest': digest, 'retryAt': None}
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

    def rescheduled():
        if calls('b.delete-failed') != [object_key]:
            return False
        failed = state()
        return failed['storage'] == 'DELETE_PENDING' and failed['retryAt'] and failed['retryAt'] != queued['retryAt']

    wait_until(rescheduled, 165, 'B did not persist retry after the first delete error')
    assert stored.read_bytes() == payload and not calls('b.delete')
    wait_until(lambda: is_storage('LOCAL'), 100, 'B did not finish deleting the retired object')
    assert state() == {'state': 'RETIRED', 'storage': 'LOCAL', 'version': 2,
                       'sizeInMySql': None, 'digest': digest, 'retryAt': None}
    assert calls('b.delete') == [object_key] and not list(stored.parent.iterdir())
    assert exchange(b, 'read', token, method='GET', params=params)[0] == 404
    return {'a_wrote_before_database_confirmation': True, 'b_confirmed_same_object_key': True,
            'object_write_calls': {'a': 1, 'b': 1}, 'stored_object_count_after_handoff': 1,
            'digest_verified_on_b_download': True, 'original_completion_receipt_replayed': True,
            'delete_failure_rescheduled': True, 'removed_objects': 1, 'final_attachment_version': 2}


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
