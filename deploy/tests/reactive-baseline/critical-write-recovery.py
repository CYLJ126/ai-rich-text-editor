#!/usr/bin/env python3
"""在隔离双实例上验证关键写入对账、版本围栏、撤权和索引接管。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import runpy
import subprocess
from threading import Barrier
import uuid


SCRIPTS = Path(__file__).resolve().parent
WORKSPACE = runpy.run_path(str(SCRIPTS / 'workspace-rename-replay.py'))
SEARCH = runpy.run_path(str(SCRIPTS / 'search-handoff.py'))


def exercise(first, second, project, scope, directory, owner, member, username):
    mysql = WORKSPACE['isolated_service'](project, 'mysql')
    post = WORKSPACE['post']
    check, wait = SEARCH['checked'], SEARCH['await_result']
    run = uuid.uuid4().hex[:12]

    def article(port, path, body, key=None):
        return post(port, '/arte/article/' + path, body, owner, key)

    def sql(query):
        return subprocess.check_output(WORKSPACE['mysql_command'](mysql), input=query,
                                       text=True, timeout=12).strip()

    def document(marker):
        return SEARCH['document'](marker, marker + '-paragraph')

    def private_search(keyword):
        return article(second, 'search/query', {'workspaceFilters': [scope], 'keyword': keyword,
                                                'mode': 'INDEXED', 'limit': 10})

    def search_ids(keyword):
        result = private_search(keyword)
        if result[0] == 503 and result[1].get('code') == 'INDEX_NOT_READY':
            return None
        page = check(result)
        assert page['mode'] == 'INDEXED'
        return {item['article']['articleId'] for item in page['items']}

    initial = 'initial' + run
    source = check(article(first, 'articles/create', {'scope': scope, 'title': initial, 'document': document(initial)},
                           run + '-create'))['value']
    article_id = source['articleId']
    resource = WORKSPACE['sql_value'](article_id)
    article_work = f"FROM arte_article_search_work WHERE kind='PRIVATE' AND resource_id={resource}"
    target = {'scope': scope, 'articleId': article_id}
    wait(lambda: search_ids(initial) == {article_id}, 'Initial article was not indexed on B')

    def save_body(marker, version):
        return {**target, 'expectedVersion': version, 'reason': 'MANUAL_SAVE', 'title': marker,
                'document': document(marker)}

    lost_title = 'disconnect' + run
    original = save_body(lost_title, source['articleVersion'])
    key = run + '-lost-save'
    receipt = WORKSPACE['drop_committed_response'](first, '/arte/article/articles/save', original, owner, key)
    other = check(article(second, 'articles/get', target))
    assert other['article']['revisionNo'] == source['revisionNo'] + 1 and lost_title in json.dumps(other['document'])
    WORKSPACE['verify_replay'](receipt, check(article(second, 'articles/save', original, key)))
    check(article(second, 'articles/save', {**original, 'title': 'unexpected' + run}, key),
          409, 'IDEMPOTENCY_CONFLICT')
    operation = WORKSPACE['sql_value'](receipt['operationId'])
    assert sql(f'SELECT COUNT(*) FROM arte_platform_command WHERE operation_id={operation};') == '1'
    assert sql(f'SELECT COUNT(*) FROM arte_platform_audit WHERE operation_id={operation};') == '1'
    saved_version = receipt['value']['articleVersion']
    assert sql(f'SELECT COUNT(*) {article_work} AND source_version={saved_version};') == '1'

    previous_version = receipt['value']['articleVersion']
    competing_titles = ('left' + run, 'right' + run)
    barrier = Barrier(2)

    def competitor(port, marker):
        barrier.wait(timeout=5)
        return article(port, 'articles/save', save_body(marker, previous_version), marker)

    with ThreadPoolExecutor(max_workers=2) as pool:
        a = pool.submit(competitor, first, competing_titles[0])
        b = pool.submit(competitor, second, competing_titles[1])
        results = [a.result(), b.result()]
    applied, conflict = sorted(results, key=lambda result: result[0])
    winner = check(applied)
    check(conflict, 409, 'VERSION_CONFLICT')
    assert winner['value']['articleVersion'] == previous_version + 1
    won_title = competing_titles[results.index(applied)]
    assert won_title in json.dumps(check(article(second, 'articles/get', target))['document'])
    revision_count = int(sql(f'SELECT COUNT(*) FROM arte_article_revision WHERE article_id={resource};'))
    assert revision_count == source['revisionNo'] + 2

    disposable = 'trash' + run
    to_delete = check(article(first, 'articles/create',
                              {'scope': scope, 'title': disposable, 'document': document(disposable)},
                              run + '-create-trash'))['value']
    trash_target = {'scope': scope, 'articleId': to_delete['articleId']}
    check(article(second, 'articles/get', trash_target))
    check(article(first, 'articles/trash', {'scope': scope, 'items': [{'articleId': to_delete['articleId'],
                           'expectedVersion': to_delete['articleVersion']}]}, run + '-cross-node-trash'))
    check(article(second, 'articles/get', trash_target), 404, 'NOT_FOUND')

    assert check(post(second, '/arte/auth/onlineInfo', {}, member))['userName'] == username
    assert check(post(first, '/arte/rbac/user/deactivateUser', {'userName': username}, owner)) is True
    assert post(second, '/arte/auth/onlineInfo', {}, member)[1]['success'] is False
    check(post(second, WORKSPACE['GET'], {'scope': scope}, member), 401, 'PLATFORM_UNAUTHENTICATED')
    assert check(post(second, '/arte/auth/onlineInfo', {}, owner))['userName'] != username

    fault = directory / 'es-fault'
    fault.touch(exist_ok=False)
    try:
        check(private_search(initial), 503, 'INDEX_NOT_READY')
        previous_title, latest_title = 'superseded' + run, 'newest' + run
        intermediate = check(article(first, 'articles/save', save_body(previous_title, previous_version + 1),
                                     run + '-superseded'))
        latest_body = save_body(latest_title, intermediate['value']['articleVersion'])
        latest_key = run + '-newest'
        latest_receipt = check(article(first, 'articles/save', latest_body, latest_key))
        latest_version = latest_receipt['value']['articleVersion']
        WORKSPACE['verify_replay'](latest_receipt, check(article(second, 'articles/save', latest_body, latest_key)))
        wait(lambda: sql(f"""SELECT COUNT(*) {article_work}
            AND source_version={latest_version} AND state='PENDING' AND error_code='INDEX_UNAVAILABLE';""") == '1',
             'No retryable work for the latest revision')
        assert sql(f'SELECT COUNT(*) {article_work};') == '1'
        (directory / 'stop-a').touch(exist_ok=False)
        wait(lambda: SEARCH['unavailable_port'](first), 'Writer A did not stop', seconds=30)
    finally:
        fault.unlink()

    wait(lambda: sql(f"""SELECT COUNT(*) {article_work} AND source_version={latest_version}
                     AND applied_version=source_version AND state='DONE' AND lease_until IS NULL;""") == '1',
         'B did not finish the latest projection')
    wait(lambda: search_ids(latest_title) == {article_id} and search_ids(previous_title) == set(),
         'Recovered index did not contain exactly the latest revision')

    trashed = check(article(second, 'articles/trash',
                            {'scope': scope, 'items': [{'articleId': article_id, 'expectedVersion': latest_version}]},
                            run + '-trash'))
    assert trashed['value']['articles'][0]['state'] == 'TRASHED'
    check(article(second, 'articles/get', target), 404, 'NOT_FOUND')
    wait(lambda: search_ids(latest_title) == set(), 'Trashed article remained indexed on B')

    return {'committed_response_lost_then_replayed': True, 'command_audit_projection_work_per_save': 1,
            'concurrent_versions': [result[0] for result in results], 'revisions_after_race': revision_count,
            'deactivated_account_denied_on_other_node': True, 'deleted_article_hidden_on_other_node': True,
            'projection_after_replay': 1,
            'survivor_indexed_latest_version': latest_version, 'trashed_article_not_found_on_survivor': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', type=int, required=True)
    parser.add_argument('--instance-b', type=int, required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--member-user-name', required=True)
    parser.add_argument('--control', type=Path, required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if args.instance_a == args.instance_b or not all(0 < port <= 65535 for port in (args.instance_a, args.instance_b)):
        parser.error('需要两个不同的回环实例端口')
    if not (args.control / 'es-relay.port').is_file() or any(
        (args.control / name).exists() for name in ('es-fault', 'es-failures', 'stop-a')
    ):
        parser.error('需要新建且已启动 Elasticsearch 代理的隔离信号目录')
    owner = os.environ.get('ARTE_CRITICAL_WRITE_OWNER_BEARER')
    member = os.environ.get('ARTE_CRITICAL_WRITE_MEMBER_BEARER')
    if not owner or not member or owner == member:
        parser.error('需要不同的合成所有者会话和成员会话')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    report = exercise(args.instance_a, args.instance_b, args.compose_project, scope, args.control,
                      owner, member, args.member_user_name)
    args.evidence.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print('Critical write, version contention, account revocation and projection handoff passed', flush=True)


if __name__ == '__main__':
    main()
