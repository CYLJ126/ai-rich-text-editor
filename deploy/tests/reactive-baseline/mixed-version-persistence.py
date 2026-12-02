#!/usr/bin/env python3
"""验证隔离环境中候选包与专用回退包的持久格式互读和接管。"""
import argparse
import json
import os
from pathlib import Path
import runpy
import subprocess
import uuid


SCRIPTS = Path(__file__).resolve().parent
SEARCH = runpy.run_path(str(SCRIPTS / 'search-handoff.py'))
WORKSPACE = runpy.run_path(str(SCRIPTS / 'workspace-rename-replay.py'))


def exercise(current, rollback, scope, bearer, project, directory):
    request, checked = SEARCH['request'], SEARCH['checked']
    await_result = SEARCH['await_result']
    verify_replay = WORKSPACE['verify_replay']
    mysql = WORKSPACE['isolated_service'](project, 'mysql')
    redis = WORKSPACE['isolated_service'](project, 'redis')
    run = 'mixed-' + uuid.uuid4().hex[:12]
    evidence = {'cursor': [], 'workspace_commands': [], 'article_revisions': [], 'conversation_commands': []}

    def api(port, prefix, route, body, key=None):
        return checked(request(port, route, body, bearer, key, prefix=prefix))

    def sql(statement):
        return subprocess.check_output(WORKSPACE['mysql_command'](mysql), input=statement,
                                       text=True, timeout=15).strip()

    tenant = scope['tenantId']
    query = {'tenantId': tenant, 'size': 1}
    expected = {scope['workspaceId']}
    for number, port in enumerate((rollback, current)):
        created = api(port, 'workspace', 'createWorkspace', {'tenantId': tenant, 'name': f'{run}-{number}'},
                      f'{run}-space-{number}')
        expected.add(created['value']['scope']['workspaceId'])

    baseline = api(current, 'workspace', 'browseAccessibleWorkspaces', {**query, 'size': 20})
    ordered = [row['scope']['workspaceId'] for row in baseline['records']]
    assert baseline['exhausted'] and len(ordered) == 3 and set(ordered) == expected

    for source, destination, direction in ((rollback, current, 'rollback-to-current'),
                                           (current, rollback, 'current-to-rollback')):
        first = api(source, 'workspace', 'browseAccessibleWorkspaces', query)
        assert not first['exhausted'] and first['nextCursor']
        assert [row['scope']['workspaceId'] for row in first['records']] == ordered[:1]
        assert WORKSPACE['read_cursor_tail'](destination, query, bearer, first['nextCursor'], tenant) == ordered[1:]
        evidence['cursor'].append(direction)

        resource = api(source, 'workspace', 'getWorkspace', {'scope': scope})
        body = {'scope': scope, 'name': f'{run}-{direction}', 'expectedVersion': resource['version'],
                'description': resource.get('description')}
        key = f'{run}-{direction}'
        applied = api(source, 'workspace', 'renameWorkspace', body, key)
        verify_replay(applied, api(destination, 'workspace', 'renameWorkspace', body, key))
        operation = applied['operationId']
        verify_replay(applied, api(destination, 'workspace', 'getWorkspaceCommandReceipt',
                                   {'operationId': operation}))
        checked(request(destination, 'renameWorkspace', {**body, 'name': f'{key}-conflict'},
                        bearer, key, prefix='workspace'), 409, 'PLATFORM_IDEMPOTENCY_CONFLICT')
        translated = api(destination, 'workspace', 'getWorkspace', {'scope': scope})
        assert translated['version'] == resource['version'] + 1 and translated['name'] == body['name']
        snapshot = WORKSPACE['snapshot'](mysql, scope, key, operation)
        assert all(snapshot[field] == 1 for field in ('receipts', 'matchingReceipt', 'matchingAudit', 'matchingOutbox'))

        def published():
            row = WORKSPACE['outbox_row'](mysql, operation)
            if row['state'] != 2 or not row['publishedAt']:
                return None
            return row['eventId'] if WORKSPACE['observed_deliveries'](
                redis, 'arte:platform:events', row['eventId'], operation) else None

        event = await_result(published, f'Outbox event was not published for {direction}')
        evidence['workspace_commands'].append({'direction': direction, 'operation': operation, 'event': event})
        print(f'{direction} directory cursor, workspace receipt and event verified', flush=True)

    creation = {'scope': scope, 'title': 'initial' + run.replace('-', ''),
                'document': SEARCH['document']('original' + run, run + '-original')}
    original = api(rollback, 'article', 'articles/create', creation, f'{run}-article')
    verify_replay(original, api(current, 'article', 'articles/create', creation, f'{run}-article'))
    first = original['value']
    target = {'scope': scope, 'articleId': first['articleId']}
    keyword = 'mixedrevision' + run[-12:]
    save = {**target, 'expectedVersion': first['articleVersion'], 'reason': 'MANUAL_SAVE', 'title': keyword,
            'document': SEARCH['document'](keyword, run + '-revised')}
    revision = api(current, 'article', 'articles/save', save, f'{run}-save')
    verify_replay(revision, api(rollback, 'article', 'articles/save', save, f'{run}-save'))
    article = api(rollback, 'article', 'articles/get', target)
    assert article['article']['revisionNo'] == first['revisionNo'] + 1
    assert keyword in json.dumps(article['document'])
    for port in (current, rollback):
        historical = api(port, 'article', 'revisions/get', {'target': target, 'revisionNo': first['revisionNo']})
        assert historical['summary']['revisionNo'] == first['revisionNo']
        assert 'original' + run in json.dumps(historical['document'])
    evidence['article_revisions'] = [first['revisionNo'], article['article']['revisionNo']]

    created = api(rollback, 'ai/conversation', 'createConversation', {'scope': scope, 'title': run},
                  f'{run}-conversation')
    conversation = {'scope': scope, 'conversationId': created['conversationId']}
    for version, (source, destination) in enumerate(((current, rollback), (rollback, current))):
        body = {**conversation, 'expectedMetadataVersion': version, 'title': f'{run}-{version}'}
        key = f'{run}-conversation-{version}'
        changed = api(source, 'ai/conversation', 'renameConversation', body, key)
        assert changed == api(destination, 'ai/conversation', 'renameConversation', body, key)
        receipt = api(destination, 'ai/conversation', 'getMetadataCommandReceipt',
                      {'scope': scope, 'commandId': changed['commandId']})
        assert receipt['receipt'] == changed
        metadata = api(destination, 'ai/conversation', 'getConversationMetadata', conversation)
        assert metadata['metadataVersion'] == version + 1 and metadata['title'] == body['title']
        evidence['conversation_commands'].append(changed['commandId'])

    def search(port, keyword):
        return request(port, 'search/query', {'workspaceFilters': [scope], 'keyword': keyword,
                                              'mode': 'INDEXED', 'limit': 10}, bearer)

    def indexed(port, keyword, article_id):
        result = search(port, keyword)
        if result[0] == 503 and result[1].get('code') == 'INDEX_NOT_READY':
            return False
        page = checked(result)
        return page['mode'] == 'INDEXED' and {row['article']['articleId'] for row in page['items']} == {article_id}

    for port in (current, rollback):
        await_result(lambda: indexed(port, keyword, target['articleId']), 'Mixed-version revision was not searchable')
    print('article revisions, AI metadata and active index verified', flush=True)

    fault = directory / 'es-fault'
    fault.touch(exist_ok=False)
    try:
        for port in (current, rollback):
            checked(search(port, keyword), 503, 'INDEX_NOT_READY')
        delayed_keyword = 'mixedrecovery' + run[-12:]
        delayed = {'scope': scope, 'title': delayed_keyword,
                   'document': SEARCH['document'](delayed_keyword, run + '-recover')}
        delayed_key = f'{run}-recover'
        pending = api(current, 'article', 'articles/create', delayed, delayed_key)
        delayed_id = pending['value']['articleId']
        literal = WORKSPACE['sql_value'](delayed_id)

        def work_rows():
            query = f"""SELECT CONCAT_WS(':', state, COALESCE(error_code, '-'), source_version,
                            COALESCE(applied_version, -1), lease_until IS NULL)
                        FROM arte_article_search_work WHERE kind='PRIVATE' AND resource_id={literal};"""
            return sql(query).splitlines()

        def retryable():
            return any(row.startswith('PENDING:INDEX_UNAVAILABLE:') for row in work_rows())

        await_result(retryable, 'No durable INDEX_UNAVAILABLE work during the fault')
        (directory / 'stop-a').touch(exist_ok=False)
        await_result(lambda: SEARCH['unavailable_port'](current), 'Candidate listener did not stop', seconds=30)
        checked(search(rollback, delayed_keyword), 503, 'INDEX_NOT_READY')
        verify_replay(pending, api(rollback, 'article', 'articles/create', delayed, delayed_key))
    finally:
        fault.unlink()

    def drained():
        for row in work_rows():
            state, error, source, applied, released = row.split(':')
            if (state, error, applied, released) == ('DONE', '-', source, '1'):
                return int(source)
        return None

    applied_version = await_result(drained, 'Rollback did not drain candidate search work')
    await_result(lambda: indexed(rollback, delayed_keyword, delayed_id), 'Recovered article was not searchable')
    failures = (directory / 'es-failures').read_text().splitlines()
    assert {'search', 'bulk'} <= set(failures)
    evidence['handoff'] = {'candidate_stopped_under_fault': True, 'same_key_replay': True,
                           'rollback_indexed_version': applied_version, 'injected_503': len(failures)}
    return evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--current', type=int, required=True)
    parser.add_argument('--rollback', type=int, required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--control', type=Path, required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if args.current == args.rollback or not all(0 < port <= 65535 for port in (args.current, args.rollback)):
        parser.error('需要两个不同的本地实例端口')
    bearer = os.environ.get('ARTE_MIXED_FORMAT_BEARER')
    if not bearer:
        parser.error('需要在 ARTE_MIXED_FORMAT_BEARER 中提供合成工作空间所有者的登录令牌')
    if not (args.control / 'es-relay.port').is_file() or any(
        (args.control / name).exists() for name in ('es-fault', 'es-failures', 'stop-a')
    ):
        parser.error('需要新建且已启动 Elasticsearch 代理的隔离信号目录')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    result = exercise(args.current, args.rollback, scope, bearer, args.compose_project, args.control)
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('Mixed-version persistence and rollback handoff passed', flush=True)


if __name__ == '__main__':
    main()
