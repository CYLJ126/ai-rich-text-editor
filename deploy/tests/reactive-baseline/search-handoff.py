#!/usr/bin/env python3
"""在隔离双实例上验收文章和会话搜索的 Elasticsearch 故障与恢复。"""

import argparse
import gzip
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import socket
from threading import Lock
import time
from urllib.parse import urlsplit
import uuid


HOP_HEADERS = {'host', 'connection', 'content-length', 'transfer-encoding', 'accept-encoding', 'server', 'date'}
# The rebuild lease lasts 90 seconds. A successor also needs polling and verification cycles.
REBUILD_RECOVERY_SECONDS = 130
CONVERSATION_SEARCH_UNAVAILABLE = '205048'


def serve(port, directory):
    lock = Lock()

    class ElasticsearchRelay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def body(self):
            if self.headers.get('Transfer-Encoding', '').lower() != 'chunked':
                return self.rfile.read(int(self.headers.get('Content-Length', '0')))
            data = bytearray()
            while True:
                size = int(self.rfile.readline().split(b';')[0], 16)
                if not size:
                    while self.rfile.readline() not in (b'\r\n', b''):
                        pass
                    return bytes(data)
                data.extend(self.rfile.read(size))
                self.rfile.read(2)

        def forward(self):
            body = self.body()
            operation = urlsplit(self.path).path.rsplit('/', 1)[-1]
            if (directory / 'es-fault').exists() and operation in ('_search', '_bulk'):
                with lock, (directory / 'es-failures').open('a', encoding='utf-8') as log:
                    log.write(operation[1:] + '\n')
                    if operation == '_bulk':
                        self.record_bulk_targets(body)
                payload = json.dumps({'error': {'type': 'unavailable_shards_exception',
                                                'reason': 'isolated acceptance failure'}, 'status': 503}).encode()
                self.reply(503, [('X-Elastic-Product', 'Elasticsearch'), ('Content-Type', 'application/json')], payload)
                return

            target = HTTPConnection('127.0.0.1', port, timeout=45)
            headers = {name: value for name, value in self.headers.items() if name.lower() not in HOP_HEADERS}
            try:
                target.request(self.command, self.path, body if body else None, headers)
                with target.getresponse() as response:
                    self.reply(response.status, response.getheaders(), response.read())
            finally:
                target.close()

        def record_bulk_targets(self, body):
            if self.headers.get('Content-Encoding', '').lower() == 'gzip':
                body = gzip.decompress(body)
            with (directory / 'es-bulk-targets').open('a', encoding='utf-8') as log:
                for line in body.splitlines():
                    for name, metadata in json.loads(line).items():
                        if name in ('create', 'delete', 'index', 'update') and isinstance(metadata, dict) and '_index' in metadata:
                            log.write(metadata['_index'] + '\n')

        def reply(self, status, headers, body):
            self.send_response(status)
            for key, value in headers:
                if key.lower() not in HOP_HEADERS:
                    self.send_header(key, value)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        do_GET = do_POST = do_PUT = do_DELETE = do_HEAD = forward

    with ThreadingHTTPServer(('127.0.0.1', 0), ElasticsearchRelay) as relay:
        (directory / 'es-relay.port').write_text(f'{relay.server_port}\n', encoding='utf-8')
        relay.serve_forever()


def request(port, route, body, bearer, key=None, prefix='article'):
    headers = {'Content-Type': 'application/json', 'Authorization': f'Bearer {bearer}'}
    if key:
        headers['Idempotency-Key'] = key
    connection = HTTPConnection('127.0.0.1', port, timeout=40)
    try:
        connection.request('POST', f'/arte/{prefix}/{route}', json.dumps(body).encode(), headers)
        with connection.getresponse() as response:
            return response.status, json.load(response)
    finally:
        connection.close()


def checked(result, status=200, code=None):
    actual, payload = result
    assert actual == status, (actual, payload.get('code'))
    if code is None:
        assert payload['success'], payload.get('code')
    else:
        assert not payload['success'] and payload['code'] == code, payload.get('code')
    return payload.get('data')


def applied(result, status=200):
    receipt = checked(result, status)
    assert receipt['status'] == 1 and receipt['delivery'] == 0
    return receipt['value']


def document(text, node_id):
    return {'schemaVersion': 'article-tiptap-v1', 'json': {'type': 'doc', 'content': [
        {'type': 'paragraph', 'attrs': {'nodeId': node_id}, 'content': [{'type': 'text', 'text': text}]},
    ]}}


def await_result(action, failure, seconds=90):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        value = action()
        if value:
            return value
        time.sleep(0.4)
    raise AssertionError(failure)


def unavailable_port(port):
    try:
        with socket.create_connection(('127.0.0.1', port), timeout=0.25):
            return False
    except ConnectionRefusedError:
        return True


def exercise_article(a, b, scope, bearer, directory):
    run = uuid.uuid4().hex
    originals = ('handoffprior' + run[:10], 'handoffremoved' + run[:10])
    latest = 'handoffcurrent' + run[:10]
    articles = [applied(request(a, 'articles/create',
                {'scope': scope, 'title': keyword, 'document': document(keyword, f'{run}-{index}')},
                bearer, f'{run}-create-{index}')) for index, keyword in enumerate(originals)]
    revised, removed = articles

    def search(keyword):
        return request(b, 'search/query', {'workspaceFilters': [scope], 'keyword': keyword,
                                          'mode': 'INDEXED', 'limit': 10}, bearer)

    def index_ids(keyword):
        status, payload = search(keyword)
        if status == 503 and payload.get('code') == 'INDEX_NOT_READY':
            return None
        result = checked((status, payload))
        assert result['mode'] == 'INDEXED'
        return {row['article']['articleId'] for row in result['items']}

    for keyword, article in zip(originals, articles):
        await_result(lambda: index_ids(keyword) == {article['articleId']}, 'Initial projection was not searchable on B')
    initial = checked(request(a, 'search/status', scope, bearer))['rebuild']

    fault = directory / 'es-fault'
    fault.touch(exist_ok=False)
    try:
        checked(search(originals[0]), 503, 'INDEX_NOT_READY')
        revision = applied(request(a, 'articles/save',
            {'scope': scope, 'articleId': revised['articleId'], 'expectedVersion': revised['articleVersion'],
             'reason': 'MANUAL_SAVE', 'title': latest, 'document': document(latest, f'{run}-0')},
            bearer, f'{run}-revise'))
        assert revision['articleVersion'] == revised['articleVersion'] + 1
        trashed = applied(request(a, 'articles/trash', {'scope': scope, 'items': [
            {'articleId': removed['articleId'], 'expectedVersion': removed['articleVersion']},
        ]}, bearer, f'{run}-trash'))['articles'][0]
        assert trashed['state'] == 'TRASHED'
        current = checked(request(b, 'articles/get', {'scope': scope, 'articleId': revised['articleId']}, bearer))
        assert current['article']['revisionNo'] == revision['revisionNo'] and latest in current['document']['canonicalJson']
        checked(request(b, 'articles/get', {'scope': scope, 'articleId': removed['articleId']}, bearer), 404, 'NOT_FOUND')

        rebuilding = applied(request(a, 'search/rebuild',
            {'scope': scope, 'action': 'start', 'expectedVersion': initial['version']}, bearer, f'{run}-rebuild'), 202)
        assert rebuilding['buildGeneration'] != initial['activeGeneration']
        targets = directory / 'es-bulk-targets'
        suffix = '-' + rebuilding['buildGeneration']
        await_result(lambda: targets.is_file() and any(name.endswith(suffix) for name in targets.read_text().splitlines()),
                     'Elasticsearch did not reject a bulk request for the new article generation', seconds=60)
        (directory / 'stop-a').touch(exist_ok=False)
        await_result(lambda: unavailable_port(a), 'Instance A was not stopped while the fault was active', seconds=25)
        checked(search(latest), 503, 'INDEX_NOT_READY')
    finally:
        fault.unlink()

    started = time.monotonic()
    state = {}

    def generation_ready():
        state.update(checked(request(b, 'search/status', scope, bearer))['rebuild'])
        return state['state'] == 'READY' and state['activeGeneration'] == rebuilding['buildGeneration']

    try:
        await_result(generation_ready, 'Instance B did not activate the new generation', REBUILD_RECOVERY_SECONDS)
    except AssertionError as failure:
        observed = {key: state.get(key) for key in ('state', 'phase', 'indexedCount', 'errorCode')}
        raise AssertionError(f'{failure}; last rebuild state: {observed}') from failure
    recovery_seconds = round(time.monotonic() - started, 2)
    await_result(lambda: index_ids(latest) == {revised['articleId']}, 'Latest version was not searchable on B')
    assert all(index_ids(keyword) == set() for keyword in originals)
    return {'search_and_bulk_503_seen': True, 'fallback_rejected': True, 'writes_confirmed_by_b_during_outage': 2,
            'a_stopped_with_fault_active': True, 'b_activated_new_generation': True,
            'generation_recovery_seconds': recovery_seconds,
            'latest_revision_found': True, 'old_revision_and_trashed_article_absent': True}


def exercise_conversation(a, b, scope, bearer, directory):
    run = uuid.uuid4().hex[:12]
    original = f'handoffprior{run}'
    current = f'handoffcurrent{run}'

    def conversation(port, route, body, key=None):
        return request(port, route, {'scope': scope, **body}, bearer, key, prefix='ai/conversation')

    revised = checked(conversation(a, 'createConversation', {'title': f'{original} alpha'}, f'{run}-alpha'))
    control = checked(conversation(a, 'createConversation', {'title': f'{original} beta'}, f'{run}-beta'))
    revised_id = revised['conversationId']
    control_id = control['conversationId']

    def search(port, keyword, size=20, cursor=None):
        body = {'query': keyword, 'size': size}
        if cursor:
            body['cursor'] = cursor
        return conversation(port, 'searchConversations', body)

    def close(port, page):
        checked(conversation(port, 'closeSearch', {'searchSessionId': page['searchSessionId']}))

    def ids(page):
        return {record['conversationId'] for record in page['records']}

    def indexed_ids(keyword):
        result = search(b, keyword)
        if result[0] == 503 and result[1].get('code') == CONVERSATION_SEARCH_UNAVAILABLE:
            return None
        page = checked(result)
        try:
            return ids(page)
        finally:
            close(b, page)

    await_result(lambda: indexed_ids(original) == {revised_id, control_id}, 'Conversation titles were not indexed on B')
    first = checked(search(a, original, 1))
    try:
        assert first['nextCursor']
        followup = checked(search(b, original, 1, first['nextCursor']))
        assert first['searchSessionId'] == followup['searchSessionId']
        assert len(ids(first)) == len(ids(followup)) == 1 and ids(first) | ids(followup) == {revised_id, control_id}
    finally:
        close(b, first)

    fault = directory / 'es-fault'
    fault.touch(exist_ok=False)
    try:
        checked(search(b, original), 503, CONVERSATION_SEARCH_UNAVAILABLE)
        target = {'conversationId': revised_id}
        previous = checked(conversation(a, 'getConversationMetadata', target))
        checked(conversation(a, 'renameConversation',
                             {**target, 'expectedMetadataVersion': previous['metadataVersion'], 'title': current},
                             f'{run}-rename'))
        stored = checked(conversation(b, 'getConversationMetadata', target))
        assert stored['title'] == current and stored['metadataVersion'] == previous['metadataVersion'] + 1
        log = directory / 'es-failures'
        await_result(lambda: log.is_file() and {'bulk', 'search'} <= set(log.read_text().splitlines()),
                     'Elasticsearch did not receive both conversation search and bulk failures')
        (directory / 'stop-a').touch(exist_ok=False)
        await_result(lambda: unavailable_port(a), 'Instance A was not stopped while the fault was active', seconds=25)
        checked(search(b, current), 503, CONVERSATION_SEARCH_UNAVAILABLE)
    finally:
        fault.unlink()

    started = time.monotonic()
    await_result(lambda: indexed_ids(current) == {revised_id} and indexed_ids(original) == {control_id},
                 'Instance B did not reconcile old and new conversation titles', seconds=120)
    return {'shared_search_session': True, 'search_and_bulk_503_seen': True, 'search_unavailable_code': CONVERSATION_SEARCH_UNAVAILABLE,
            'b_verified_current_metadata_during_outage': True, 'a_stopped_with_fault_active': True,
            'latest_title_found': True, 'old_title_absent_and_control_found': True,
            'search_recovery_seconds': round(time.monotonic() - started, 2)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    relay = commands.add_parser('relay')
    relay.add_argument('--upstream-port', required=True, type=int)
    relay.add_argument('--control', required=True, type=Path)
    for name in ('verify', 'verify-conversation'):
        check = commands.add_parser(name)
        check.add_argument('--instance-a', required=True, type=int)
        check.add_argument('--instance-b', required=True, type=int)
        check.add_argument('--tenant-id', required=True)
        check.add_argument('--workspace-id', required=True)
        check.add_argument('--control', required=True, type=Path)
        check.add_argument('--evidence', required=True, type=Path)
    args = parser.parse_args()
    if args.command == 'relay':
        serve(args.upstream_port, args.control)
        return
    if args.instance_a == args.instance_b or not 0 < min(args.instance_a, args.instance_b) <= max(args.instance_a, args.instance_b) <= 65535:
        parser.error('需要两个不同的本地实例端口')
    bearer = os.environ.get('ARTE_SEARCH_HANDOFF_BEARER')
    if not bearer:
        parser.error('需要在 ARTE_SEARCH_HANDOFF_BEARER 中提供合成用户的令牌')
    if any((args.control / name).exists() for name in ('es-fault', 'es-failures', 'es-bulk-targets', 'stop-a')):
        parser.error('需要使用独立且尚未执行验收的控制目录')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    exercise = exercise_article if args.command == 'verify' else exercise_conversation
    result = exercise(args.instance_a, args.instance_b, scope, bearer, args.control)
    args.evidence.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(f'{args.command}：跨实例故障恢复验收通过')


if __name__ == '__main__':
    main()
