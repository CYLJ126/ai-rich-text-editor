#!/usr/bin/env python3
"""复跑响应式持久层剩余专项的本地双实例验收。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import runpy
import selectors
import subprocess
import uuid


SCRIPTS = Path(__file__).resolve().parent
WORKSPACE = runpy.run_path(str(SCRIPTS / 'workspace-rename-replay.py'))
SEARCH = runpy.run_path(str(SCRIPTS / 'search-handoff.py'))
SUMMARY = '/arte/base/summary/'
STICKY = '/arte/dw/sticky/'
ONLINE = '/arte/auth/onlineInfo'


def access(args, owner, member):
    a, b = args.instance_a, args.instance_b
    post, ok = WORKSPACE['post'], WORKSPACE['successful']
    checked = SEARCH['checked']
    run = uuid.uuid4()
    allowed = ['summary:list', 'sticky:add', 'sticky:update', 'sticky:delete', 'sticky:list']

    def permissions(operations):
        response = post(a, '/arte/rbac/user/assignOperationsToUser',
                        {'userName': args.member_name, 'menuOperations': operations}, owner)
        assert ok(response) is True

    permissions(allowed)
    profile = ok(post(b, ONLINE, {}, member))
    assert profile['userName'] == args.member_name
    summary = {'targetId': 1_000_000_000 + run.int % 800_000_000, 'type': 's13'}
    assert ok(post(a, SUMMARY + 'saveSummary', {**summary, 'content': 'before-' + run.hex}, owner))
    initial = ok(post(b, SUMMARY + 'getSummaryByTargetIdAndType', summary, member))
    assert initial['content'] == 'before-' + run.hex
    assert ok(post(a, SUMMARY + 'saveSummary', {**summary, 'content': 'after-' + run.hex}, owner))
    current = ok(post(b, SUMMARY + 'getSummaryByTargetIdAndType', summary, member))
    assert current['id'] == initial['id'] and current['content'] == 'after-' + run.hex

    title = f'Private note {run.hex[:12]}'
    note = ok(post(a, STICKY + 'addSticky', {'title': title, 'content': 'first'}, member))
    note_id = {'id': note['id']}
    listed = {'current': 1, 'size': 20, 'title': title}
    assert ok(post(b, STICKY + 'getStickyById', note_id, owner)) is None

    def list_id():
        status, data = post(b, STICKY + 'listStickies', listed, member)
        assert status == 200
        return [row['id'] for row in data['records']]

    assert list_id() == [note['id']]
    assert ok(post(a, STICKY + 'updateSticky', {**note_id, 'title': title, 'content': 'updated',
                                              'endDate': '2030-01-01'}, member)) is True
    assert ok(post(b, STICKY + 'getStickyById', note_id, member))['content'] == 'updated'
    assert ok(post(a, STICKY + 'deleteSticky', note_id, member)) is True
    assert list_id() == []
    closed = ok(post(b, STICKY + 'getStickyById', note_id, member))
    assert closed['content'] == 'updated'

    checks = ((SUMMARY + 'getSummaryByTargetIdAndType', summary),
              (STICKY + 'getStickyById', note_id), (STICKY + 'listStickies', listed))
    permissions([operation for operation in allowed if operation not in ('summary:list', 'sticky:list')])
    try:
        for route, body in checks:
            checked(post(b, route, body, member), 403, 'PLATFORM_ACCESS_DENIED')
        assert ok(post(b, ONLINE, {}, member))['userName'] == args.member_name
    finally:
        permissions(allowed)
    assert ok(post(b, checks[0][0], summary, member)) == current
    assert ok(post(b, checks[1][0], note_id, member)) == closed
    assert list_id() == []
    return {'summary_reuses_natural_key': True, 'sticky_closed_hidden_from_list': True,
            'foreign_sticky_hidden': True, 'current_session_denied_on_b': len(checks),
            'same_session_restored': True}



def mysql_text(mysql, statement, admin=False):
    return subprocess.check_output(WORKSPACE['mysql_command'](mysql, admin=admin), input=statement,
                                   text=True, timeout=12).strip()


@contextmanager
def lock_preference(mysql, subject):
    with subprocess.Popen(WORKSPACE['mysql_command'](mysql), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          text=True) as barrier:
        try:
            barrier.stdin.write('SET SESSION wait_timeout=20; START TRANSACTION;\n'
                               'SELECT CONNECTION_ID() FROM arte_platform_workspace_preference '
                               f"WHERE subject_id={WORKSPACE['sql_value'](subject)} FOR UPDATE;\n")
            barrier.stdin.flush()
            with selectors.DefaultSelector() as ready:
                ready.register(barrier.stdout, selectors.EVENT_READ)
                assert ready.select(5), 'The fixture did not lock the preference'
                yield int(barrier.stdout.readline())
        finally:
            try:
                barrier.communicate('ROLLBACK;\n', timeout=5)
            except subprocess.TimeoutExpired:
                barrier.kill()
                barrier.communicate()
        assert barrier.returncode == 0


def commands(args, owner, member):
    a, b = args.instance_a, args.instance_b
    post, ok = WORKSPACE['post'], WORKSPACE['successful']
    checked, wait = SEARCH['checked'], SEARCH['await_result']
    mysql = WORKSPACE['isolated_service'](args.compose_project, 'mysql')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    run = 'pref-' + uuid.uuid4().hex[:12]
    read = '/arte/workspace/getWorkspacePreference'
    write = '/arte/workspace/updateWorkspacePreference'
    receipt_route = '/arte/workspace/getWorkspaceCommandReceipt'
    subject = WORKSPACE['sql_value'](args.member_subject_id)

    def effects(operation):
        identity = WORKSPACE['sql_value'](operation)
        return mysql_text(mysql, f"""SELECT CONCAT_WS(':',
            (SELECT COUNT(*) FROM arte_platform_command WHERE operation_id={identity}),
            (SELECT COUNT(*) FROM arte_platform_audit WHERE operation_id={identity}),
            (SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type='preference:updated'
             AND JSON_UNQUOTE(JSON_EXTRACT(event,'$.attributes.operationId'))={identity}));""")

    ok(post(a, '/arte/workspace/initializePersonalWorkspace', {}, member, run + '-initialize'))
    initial = ok(post(b, read, {}, member))
    body = {'expectedPreferenceVersion': initial['version'], 'startupScope': scope, 'lastScope': None, 'favorites': []}
    accepted = WORKSPACE['drop_committed_response'](a, write, body, member, run)
    assert effects(accepted['operationId']) == '1:1:1'
    assert ok(post(b, read, {}, member))['startupScope'] == scope
    WORKSPACE['verify_replay'](accepted, ok(post(b, write, body, member, run)))
    WORKSPACE['verify_replay'](accepted, ok(post(b, receipt_route, {'operationId': accepted['operationId']}, member)))
    checked(post(b, write, {**body, 'favorites': [scope]}, member, run), 409, 'PLATFORM_IDEMPOTENCY_CONFLICT')

    names = [run + '-left', run + '-right']
    requests = [{**body, 'expectedPreferenceVersion': accepted['resultVersion'], 'lastScope': scope},
                {**body, 'expectedPreferenceVersion': accepted['resultVersion'], 'favorites': [scope]}]

    def waiters(blocker):
        statement = f"""
            SELECT COUNT(DISTINCT w.REQUESTING_THREAD_ID)
            FROM performance_schema.data_lock_waits w
            JOIN performance_schema.threads b ON b.THREAD_ID=w.BLOCKING_THREAD_ID
            JOIN performance_schema.data_locks l
              ON l.ENGINE=w.ENGINE AND l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
            WHERE b.PROCESSLIST_ID={blocker} AND l.OBJECT_SCHEMA=DATABASE()
              AND l.OBJECT_NAME='arte_platform_workspace_preference' AND l.LOCK_STATUS='WAITING';"""
        return int(mysql_text(mysql, statement, admin=True))

    with ThreadPoolExecutor(max_workers=2) as clients:
        with lock_preference(mysql, args.member_subject_id) as blocker:
            pending = [clients.submit(post, port, write, choices, member, key)
                       for port, choices, key in zip((a,b), requests, names)]
            observed = wait(lambda: waiters(blocker), 'The preference row lock wait was not observed', seconds=8)
            assert all(not future.done() for future in pending)
        results = [future.result(timeout=25) for future in pending]
    assert sorted(response[0] for response in results) == [200,409]
    winner_pos = next(index for index, pair in enumerate(results) if pair[0] == 200)
    winner = ok(results[winner_pos])
    checked(results[1-winner_pos], 409, 'PLATFORM_VERSION_CONFLICT')
    winner_key, loser_key = map(WORKSPACE['sql_value'], (names[winner_pos], names[1-winner_pos]))
    assert winner['resultVersion'] == accepted['resultVersion'] + 1
    assert effects(winner['operationId']) == '1:1:1'
    command_filter = f"FROM arte_platform_command WHERE actor_id={subject} AND command_type='preference:update'"
    assert mysql_text(mysql, f'SELECT COUNT(*) {command_filter} AND operation_key={winner_key};') == '1'
    assert mysql_text(mysql, f'SELECT COUNT(*) {command_filter} AND operation_key={loser_key};') == '0'
    prefs = ok(post(b, read, {}, member))
    assert prefs == winner['value']

    workspace = ok(post(a, WORKSPACE['GET'], {'scope': scope}, owner))
    membership = WORKSPACE['workspace_member'](a, scope, owner, args.member_subject_id)
    WORKSPACE['remove_member'](a, scope, owner, membership, workspace['version'])
    masked = ok(post(b, read, {}, member))
    assert masked['version'] == prefs['version'] and masked['startupScope'] != scope
    assert masked['lastScope'] is None and scope not in masked['favorites']
    checked(post(b, receipt_route, {'operationId': accepted['operationId']}, member), 404, 'PLATFORM_NOT_FOUND')
    checked(post(b, write, body, member, run), 404, 'PLATFORM_NOT_FOUND')
    assert mysql_text(mysql, f"""
        SELECT version FROM arte_platform_workspace_preference WHERE subject_id={subject};
        """) == str(prefs['version'])
    return {'lost_response_then_same_receipt': True, 'committed_receipt_audit_event': '1:1:1',
            'preference_row_waiters_observed': observed, 'concurrent_http_status': [pair[0] for pair in results],
            'losing_command_absent': True, 'revoked_preferences_filtered_and_replay_hidden': True}

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    scenarios = {'access': access, 'commands': commands}
    parser.add_argument('--scenario', choices=scenarios, required=True)
    parser.add_argument('--instance-a', type=int, required=True)
    parser.add_argument('--instance-b', type=int, required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--member-subject-id', required=True)
    parser.add_argument('--member-name', required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if args.instance_a == args.instance_b or not all(0 < port <= 65535 for port in (args.instance_a, args.instance_b)):
        parser.error('需要两个不同的回环实例端口')
    if not re.fullmatch(r'arte-s13-remaining-[0-9]{14}', args.compose_project):
        parser.error('需要本演练专用的隔离 Compose 项目')
    owner = os.environ.get('ARTE_S13_TEST_OWNER_BEARER')
    member = os.environ.get('ARTE_S13_TEST_MEMBER_BEARER')
    if not owner or not member or owner == member:
        parser.error('需要不同的合成所有者会话和成员会话')
    report = scenarios[args.scenario](args, owner, member)
    args.evidence.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(f'{args.scenario} live cross-node acceptance passed', flush=True)


if __name__ == '__main__':
    main()
