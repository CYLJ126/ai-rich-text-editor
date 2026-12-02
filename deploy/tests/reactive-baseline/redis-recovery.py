#!/usr/bin/env python3
"""验证隔离 Redis 冷读、故障期间的访问边界及双实例恢复。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import time
import uuid


SCRIPTS = Path(__file__).resolve().parent
WORKSPACE = runpy.run_path(str(SCRIPTS / 'workspace-rename-replay.py'))
AWAIT = runpy.run_path(str(SCRIPTS / 'search-handoff.py'))['await_result']
ONLINE = '/arte/auth/onlineInfo'
DISPLAY = '/arte/rbac/user/getUserByName'


def exercise(first, second, project, scope, owner, member, subject, username):
    mysql = WORKSPACE['isolated_service'](project, 'mysql')
    redis = WORKSPACE['isolated_service'](project, 'redis')
    post, successful = WORKSPACE['post'], WORKSPACE['successful']

    def sql(statement):
        return subprocess.check_output(WORKSPACE['mysql_command'](mysql, admin=True),
                                       input=statement, text=True, timeout=12).strip()

    def redis_cli(*arguments, timeout=5):
        return subprocess.check_output(['docker', 'exec', redis, 'redis-cli', '--raw', *arguments],
                                       text=True, timeout=timeout).strip()

    def display(port):
        return successful(post(port, DISPLAY, {'userName': username}, owner))

    def profile_sql_count():
        return int(sql("""SELECT COUNT(*) FROM mysql.general_log
            WHERE SUBSTRING_INDEX(user_host, '[', 1)='arte' AND command_type IN ('Query', 'Execute')
              AND LOWER(CONVERT(argument USING utf8mb4)) LIKE 'select id, user_name, status, mobile, email, description,%';"""))

    def cache_keys():
        return redis_cli('--scan', '--pattern', f'*:userCache:v1:{username}').splitlines()

    def confirmed_invalidations():
        return int(sql("""SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type='CACHE_INVALIDATE'
            AND state=2 AND published_at IS NOT NULL AND lease_token IS NULL
            AND JSON_UNQUOTE(JSON_EXTRACT(event,'$.attributes.cacheName'))='userCache';"""))

    def outcome(port, path, body, token, key=None):
        start = time.monotonic()
        status, payload = post(port, path, body, token, key)
        return {'http': status, 'code': payload.get('code'), 'success': bool(payload.get('success')),
                'elapsed_ms': round((time.monotonic() - start) * 1000, 3)}

    run = 'redis-' + uuid.uuid4().hex[:10]
    workspace = successful(post(first, WORKSPACE['GET'], {'scope': scope}, owner))
    original = {'scope': scope, 'name': run, 'expectedVersion': workspace['version'],
                'description': workspace.get('description')}
    written = successful(post(first, WORKSPACE['RENAME'], original, owner, run))
    assert successful(post(second, WORKSPACE['GET'], {'scope': scope}, member))['scope'] == scope
    assert successful(post(first, ONLINE, {}, member))['userName'] == username

    query = {'tenantId': scope['tenantId'], 'size': 1}
    first_page = successful(post(first, WORKSPACE['DIRECTORY'], query, owner))
    cursor = first_page['nextCursor']
    cursor_key = f'arte:platform:cursor:v3:{cursor}'
    cursor_query = {**query, 'cursor': cursor}
    assert cursor and int(redis_cli('PTTL', cursor_key)) > 0
    assert successful(post(second, WORKSPACE['DIRECTORY'], cursor_query, owner))['records']

    # Only the disposable MySQL records statement counts. Raw log rows stay in the test container.
    sql("SET GLOBAL log_output='TABLE'; SET GLOBAL general_log=ON;")
    try:
        assert not cache_keys(), 'Run with a new synthetic display account'
        before = profile_sql_count()
        first_profile = display(first)
        cache_key, = cache_keys()
        cold = profile_sql_count() - before
        assert cold == 1 and int(redis_cli('PTTL', cache_key)) > 0
        before = profile_sql_count()
        assert display(second) == first_profile
        warm = profile_sql_count() - before
        assert warm == 0

        old_count = confirmed_invalidations()
        updated = successful(post(first, '/arte/rbac/user/updateUser',
                                  {'id': first_profile['id'], 'description': run}, owner))
        assert updated is True
        AWAIT(lambda: confirmed_invalidations() > old_count and not cache_keys(),
              'Committed cache invalidation did not clear the shared cache')
        assert display(second)['description'] == run
        assert cache_keys()

        current = successful(post(first, WORKSPACE['GET'], {'scope': scope}, owner))
        target = WORKSPACE['workspace_member'](first, scope, owner, subject)
        removal = WORKSPACE['remove_member'](first, scope, owner, target, current['version'])
        assert removal['status'] == 1

        before = profile_sql_count()
        assert redis_cli('CLIENT', 'PAUSE', '9500', 'ALL') == 'OK'
        routes = (
            ('online', second, ONLINE, {}, member, None),
            ('cursor', second, WORKSPACE['DIRECTORY'], cursor_query, owner, None),
            ('display', first, DISPLAY, {'userName': username}, owner, None),
            ('replay', first, WORKSPACE['RENAME'], original, owner, run),
        )
        with ThreadPoolExecutor(max_workers=len(routes)) as clients:
            futures = {name: clients.submit(outcome, port, path, body, token, key)
                       for name, port, path, body, token, key in routes}
            fault = {name: future.result(timeout=12) for name, future in futures.items()}
        for name, response in fault.items():
            assert (response['http'], response['code'], response['success']) == (
                503, 'PLATFORM_AUTHORITY_UNAVAILABLE', False), (name, response)
        outage_display_sql = profile_sql_count() - before
        assert outage_display_sql == 0
    finally:
        sql("SET GLOBAL general_log=OFF;")

    assert redis_cli('PING', timeout=12) == 'PONG'
    assert successful(post(second, ONLINE, {}, member))['userName'] == username
    denied = outcome(second, WORKSPACE['GET'], {'scope': scope}, member)
    assert (denied['http'], denied['code']) == (404, 'PLATFORM_NOT_FOUND')
    assert display(first)['description'] == run
    WORKSPACE['verify_replay'](written, successful(post(second, WORKSPACE['RENAME'], original, owner, run)))
    op = WORKSPACE['sql_value'](written['operationId'])
    assert sql(f'SELECT COUNT(*) FROM arte_platform_command WHERE operation_id={op};') == '1'

    assert redis_cli('DEL', cursor_key) == '1'
    expired = outcome(second, WORKSPACE['DIRECTORY'], cursor_query, owner)
    assert (expired['http'], expired['code']) == (410, 'PLATFORM_CURSOR_EXPIRED')
    assert successful(post(second, WORKSPACE['DIRECTORY'], query, owner))['nextCursor']
    assert post(first, '/arte/auth/logout', {}, member)[1]['success']
    assert not post(second, ONLINE, {}, member)[1]['success']
    assert successful(post(second, ONLINE, {}, owner))['userName']

    return {'display_profile_sql': {'cold': cold, 'warm_cross_node': warm, 'during_fault': outage_display_sql},
            'cache_invalidation_confirmed': True, 'fault': fault, 'member_after_recovery': denied,
            'same_receipt_replayed': True, 'expired_cursor': expired, 'current_session_logout_cross_node': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', type=int, required=True)
    parser.add_argument('--instance-b', type=int, required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--member-subject-id', required=True)
    parser.add_argument('--member-user-name', required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if args.instance_a == args.instance_b or not all(0 < port <= 65535 for port in (args.instance_a, args.instance_b)):
        parser.error('需要两个不同的回环实例端口')
    if not re.fullmatch(r'arte-s13-redis-fault-[0-9]{14}', args.compose_project):
        parser.error('需要本演练专用的隔离 Compose 项目')
    if not re.fullmatch(r'[a-zA-Z0-9_-]{1,64}', args.member_user_name):
        parser.error('合成账号名格式无效')
    owner = os.environ.get('ARTE_REDIS_TEST_OWNER_BEARER')
    member = os.environ.get('ARTE_REDIS_TEST_MEMBER_BEARER')
    if not owner or not member or owner == member:
        parser.error('需要不同的合成所有者会话和成员会话')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    result = exercise(args.instance_a, args.instance_b, args.compose_project, scope, owner, member,
                      args.member_subject_id, args.member_user_name)
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('Redis cold read, timeout, invalidation and recovery passed', flush=True)


if __name__ == '__main__':
    main()
