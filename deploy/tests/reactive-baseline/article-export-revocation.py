#!/usr/bin/env python3
"""验证已就绪导出文件按当前权限跨实例撤权及恢复。"""
import argparse
import hashlib
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
from urllib.parse import urlencode
import uuid


SCRIPTS = Path(__file__).resolve().parent
WORKSPACE = runpy.run_path(str(SCRIPTS / 'workspace-rename-replay.py'))
SEARCH = runpy.run_path(str(SCRIPTS / 'search-handoff.py'))
STATUS = '/arte/article/exports/status'


def download(port, scope, job, bearer):
    connection = HTTPConnection('127.0.0.1', port, timeout=25)
    try:
        path = '/arte/article/exports/download?' + urlencode({**scope, 'id': job})
        connection.request('GET', path, headers={'Authorization': f'Bearer {bearer}'})
        with connection.getresponse() as response:
            headers = {name: response.getheader(name) for name in
                       ('Content-Type', 'Content-Disposition', 'Cache-Control')}
            return response.status, headers, response.read()
    finally:
        connection.close()


def exercise(first, second, project, scope, bearer):
    mysql = WORKSPACE['isolated_service'](project, 'mysql')
    post, successful = WORKSPACE['post'], WORKSPACE['successful']
    run = uuid.uuid4().hex[:12]
    original = f'exportOriginal{run}'
    newest = f'exportLater{run}'

    def success(port, path, body, key=None):
        return successful(post(port, '/arte/' + path, body, bearer, key))

    def policy():
        return success(first, 'workspace/getWorkspacePolicy', {'scope': scope})

    def update_export_types(types, operation):
        view = policy()
        rules = {**view['policy']['rules'], 'exportTypes': types}
        body = {'scope': scope, 'expectedWorkspaceVersion': view['workspaceVersion'],
                'expectedPolicyVersion': view['policy']['version'],
                'expectedTenantPolicyVersion': view['tenantPolicyVersion'], 'rules': rules}
        receipt = success(first, 'workspace/updateWorkspacePolicy', body, f'{run}-{operation}')
        assert receipt['status'] == 1 and receipt['delivery'] == 0
        assert receipt['resultVersion'] == view['policy']['version'] + 1
        assert set(receipt['value']['rules']['exportTypes']) == set(types)
        return receipt['resultVersion']

    initial_types = policy()['policy']['rules']['exportTypes']
    if 'article' not in initial_types:
        initial_types = [*initial_types, 'article']
        update_export_types(initial_types, 'enable-fixture-export')

    created = success(first, 'article/articles/create',
                      {'scope': scope, 'title': original, 'document': SEARCH['document'](original, original)},
                      f'{run}-article')['value']
    target = {'scope': scope, 'articleId': created['articleId']}
    fixed = created['revisionNo']
    receipt = success(first, 'article/exports/create', {'target': target, 'revisionNo': fixed, 'format': 'MARKDOWN'},
                      f'{run}-export')
    assert receipt['status'] == 1 and receipt['delivery'] == 0 and receipt['value']['state'] == 'PENDING'
    job = receipt['value']['id']
    lookup = {'scope': scope, 'id': job}

    def ready():
        status = successful(post(second, STATUS, lookup, bearer))
        assert status['id'] == job and status['target'] == target and status['revisionNo'] == fixed
        assert status['format'] == 'MARKDOWN' and status['state'] in ('PENDING', 'READY'), status['state']
        return status if status['state'] == 'READY' else None

    baseline_status = SEARCH['await_result'](ready, 'Export worker did not generate the fixed revision')
    status, headers, exported = download(second, scope, job, bearer)
    assert status == 200 and original.encode() in exported and newest.encode() not in exported
    assert headers['Content-Disposition'].startswith('attachment') and f'article-r{fixed}.md' in headers['Content-Disposition']
    assert {'private', 'no-store'} <= {value.strip() for value in headers['Cache-Control'].split(',')}
    digest = hashlib.sha256(exported).hexdigest()

    def persisted():
        query = f"""
            SELECT JSON_OBJECT('id', id, 'state', state, 'revision', revision_no, 'format', format,
                               'subject', subject_id, 'created', created_at, 'sha256', LOWER(SHA2(payload, 256)))
            FROM arte_article_export WHERE tenant_id={WORKSPACE['sql_value'](scope['tenantId'])}
              AND workspace_id={WORKSPACE['sql_value'](scope['workspaceId'])}
              AND article_id={WORKSPACE['sql_value'](created['articleId'])};
        """
        result = subprocess.check_output(WORKSPACE['mysql_command'](mysql), input=query, text=True, timeout=15)
        row, = result.splitlines()
        return json.loads(row)

    basis = persisted()
    assert (basis['id'], basis['state'], basis['revision'], basis['sha256']) == (job, 'READY', fixed, digest)
    latest_write = {'scope': scope, 'articleId': created['articleId'], 'expectedVersion': created['articleVersion'],
                    'reason': 'MANUAL_SAVE', 'title': newest, 'document': SEARCH['document'](newest, newest)}
    updated = success(first, 'article/articles/save', latest_write, f'{run}-later-revision')['value']
    assert updated['revisionNo'] == fixed + 1

    revoked = update_export_types([value for value in initial_types if value != 'article'], 'revoke-export')
    try:
        # The first request to B after the write on A is a download with the original session.
        denied_code, denied_headers, denied_body = download(second, scope, job, bearer)
        assert denied_headers['Content-Disposition'] is None
        assert denied_headers['Content-Type'].startswith('application/json')
        assert original.encode() not in denied_body and newest.encode() not in denied_body
        denied = json.loads(denied_body)
        assert (denied_code, denied.get('success'), denied.get('code')) == (403, False, 'ACCESS_DENIED')
        status_code, status_body = post(second, STATUS, lookup, bearer)
        assert (status_code, status_body.get('success'), status_body.get('code')) == (403, False, 'ACCESS_DENIED')
        article = success(second, 'article/articles/get', target)
        assert article['article']['revisionNo'] == updated['revisionNo'] and newest in json.dumps(article['document'])
        assert persisted() == basis
    finally:
        restored = update_export_types(initial_types, 'restore-export')

    assert restored == revoked + 1
    assert ready() == baseline_status
    after_code, after_headers, after = download(second, scope, job, bearer)
    assert after_code == 200 and after_headers == headers and after == exported
    assert persisted() == basis
    return {'fixed_revision': fixed, 'current_article_revision': updated['revisionNo'],
            'download_sha256': digest, 'download_bytes': len(exported), 'download_headers': headers,
            'denied': {'download': denied_code, 'status': status_code, 'code': 'ACCESS_DENIED',
                       'file_bytes_or_attachment_header': False},
            'article_readable_during_revocation': True, 'restored_policy_version': restored,
            'original_job_and_payload_preserved': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', type=int, required=True)
    parser.add_argument('--instance-b', type=int, required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if args.instance_a == args.instance_b or not all(0 < port <= 65535 for port in (args.instance_a, args.instance_b)):
        parser.error('需要两个不同的回环实例端口')
    if not re.fullmatch(r'arte-s13-export-revoke-[0-9]{14}', args.compose_project):
        parser.error('需要本演练专用的隔离 Compose 项目')
    bearer = os.environ.get('ARTE_EXPORT_TEST_BEARER')
    if not bearer:
        parser.error('需要在 ARTE_EXPORT_TEST_BEARER 中提供合成空间所有者的会话')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    result = exercise(args.instance_a, args.instance_b, args.compose_project, scope, bearer)
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('Cross-instance export revocation and restoration passed', flush=True)


if __name__ == '__main__':
    main()
