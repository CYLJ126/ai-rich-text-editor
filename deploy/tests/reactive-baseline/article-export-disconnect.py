#!/usr/bin/env python3
"""验证导出下载中途断连后，原作业可从另一实例完整下载。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
from http.client import HTTPConnection, IncompleteRead
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import re
import runpy
from urllib.parse import urlencode
import uuid


SCRIPTS = Path(__file__).resolve().parent
HANDOFF = runpy.run_path(str(SCRIPTS / 'article-export-handoff.py'))
EXPORT = HANDOFF['EXPORT']
WORKSPACE = HANDOFF['WORKSPACE']
SEARCH = HANDOFF['SEARCH']
PREFIX_BYTES = 8192


def interrupted_download(upstream, scope, job, bearer, expected_length):
    path = '/arte/article/exports/download?' + urlencode({**scope, 'id': job})
    authorization = f'Bearer {bearer}'

    class Relay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            assert self.path == path and self.headers['Authorization'] == authorization
            original = HTTPConnection('127.0.0.1', upstream, timeout=20)
            try:
                original.request('GET', self.path, headers={'Authorization': self.headers['Authorization']})
                with original.getresponse() as response:
                    assert response.status == 200
                    length = response.getheader('Content-Length')
                    assert length is None or int(length) == expected_length
                    self.send_response(response.status)
                    self.send_header('Content-Length', str(expected_length))
                    self.send_header('Connection', 'close')
                    for name in ('Content-Type', 'Content-Disposition', 'Cache-Control'):
                        self.send_header(name, response.getheader(name))
                    self.end_headers()
                    self.wfile.write(response.read(PREFIX_BYTES))
                    self.wfile.flush()
                    # Close both hops after forwarding real file bytes while the client expects the full length.
                    self.close_connection = True
            finally:
                original.close()

    with HTTPServer(('127.0.0.1', 0), Relay) as relay, ThreadPoolExecutor(max_workers=1) as client:
        relay.timeout = 20
        request = client.submit(relay.handle_request)
        connection = HTTPConnection('127.0.0.1', relay.server_port, timeout=25)
        try:
            connection.request('GET', path, headers={'Authorization': authorization})
            with connection.getresponse() as response:
                assert response.status == 200 and int(response.getheader('Content-Length')) == expected_length
                try:
                    response.read()
                except IncompleteRead as failure:
                    partial = failure.partial
                    assert failure.expected == expected_length - PREFIX_BYTES
                else:
                    raise AssertionError('The client unexpectedly received the complete file')
        finally:
            connection.close()
            request.result(timeout=25)
    assert len(partial) == PREFIX_BYTES
    return partial


def exercise(first, second, project, scope, bearer):
    mysql = WORKSPACE['isolated_service'](project, 'mysql')
    post, successful = WORKSPACE['post'], WORKSPACE['successful']
    run = uuid.uuid4().hex[:12]
    original, later = f'downloadOriginal{run}', f'downloadLater{run}'

    def api(port, route, body, key=None):
        return successful(post(port, '/arte/' + route, body, bearer, key))

    content = [{'type': 'paragraph', 'attrs': {'nodeId': f'{run}-{i}'}, 'content': [
        {'type': 'text', 'text': f'{original} {i} ' + 'x' * 3072},
    ]} for i in range(32)]
    create = {'scope': scope, 'title': original,
              'document': {'schemaVersion': 'article-tiptap-v1', 'json': {'type': 'doc', 'content': content}}}
    article = api(first, 'article/articles/create', create, f'{run}-article')['value']
    target = {'scope': scope, 'articleId': article['articleId']}
    fixed_revision = article['revisionNo']
    export = {'target': target, 'revisionNo': fixed_revision, 'format': 'MARKDOWN'}
    receipt = api(first, 'article/exports/create', export, f'{run}-export')
    assert receipt['status'] == 1 and receipt['delivery'] == 0
    job = receipt['value']['id']
    lookup = {'scope': scope, 'id': job}

    def ready(port):
        status = successful(post(port, EXPORT['STATUS'], lookup, bearer))
        assert status['state'] in ('PENDING', 'READY'), status['state']
        return status if status['state'] == 'READY' else None

    def persisted():
        return HANDOFF['export_job'](mysql, scope, article['articleId'])

    baseline_status = SEARCH['await_result'](lambda: ready(first), 'A did not observe the READY export')
    assert baseline_status == {**receipt['value'], 'state': 'READY'}
    status, headers, baseline = EXPORT['download'](first, scope, job, bearer)
    assert status == 200 and len(baseline) > PREFIX_BYTES and original.encode() in baseline
    digest = hashlib.sha256(baseline).hexdigest()
    before = persisted()
    assert (before['id'], before['state'], before['revision'], before['bytes'], before['sha256']) == (
        job, 'READY', fixed_revision, len(baseline), digest)

    save = {**target, 'expectedVersion': article['articleVersion'], 'reason': 'MANUAL_SAVE', 'title': later,
            'document': SEARCH['document'](later, later)}
    current = api(first, 'article/articles/save', save, f'{run}-later')['value']
    assert current['revisionNo'] == fixed_revision + 1

    partial = interrupted_download(first, scope, job, bearer, len(baseline))
    assert partial == baseline[:PREFIX_BYTES]
    assert persisted() == before
    assert ready(second) == baseline_status
    assert EXPORT['download'](second, scope, job, bearer) == (200, headers, baseline)
    assert persisted() == before
    return {'client_received_incomplete_http_body': True, 'partial_bytes': len(partial), 'complete_bytes': len(baseline),
            'sha256': digest, 'fixed_revision': fixed_revision, 'current_article_revision': current['revisionNo'],
            'same_job_ready_after_disconnect': True, 'cross_node_full_download_matches': True, 'persisted_job_count': 1}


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
    if not re.fullmatch(r'arte-s13-export-disconnect-[0-9]{14}', args.compose_project):
        parser.error('需要本演练专用的隔离 Compose 项目')
    bearer = os.environ.get('ARTE_EXPORT_TEST_BEARER')
    if not bearer:
        parser.error('需要在 ARTE_EXPORT_TEST_BEARER 中提供合成空间所有者的会话')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    report = exercise(args.instance_a, args.instance_b, args.compose_project, scope, bearer)
    args.evidence.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print('Interrupted download followed by identical cross-node download passed', flush=True)


if __name__ == '__main__':
    main()
