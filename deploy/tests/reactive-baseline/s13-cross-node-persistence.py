#!/usr/bin/env python3
"""复跑响应式持久层剩余专项的本地双实例验收。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import selectors
import subprocess
from threading import Barrier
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

def cache(args, owner, _member):
    mysql = WORKSPACE['isolated_service'](args.compose_project, 'mysql')
    redis = WORKSPACE['isolated_service'](args.compose_project, 'redis')
    post, ok = WORKSPACE['post'], WORKSPACE['successful']
    wait = SEARCH['await_result']
    a, b = args.instance_a, args.instance_b

    def sql(statement):
        return mysql_text(mysql, statement, admin=True)

    def cli(*options):
        return subprocess.check_output(['docker', 'exec', redis, 'redis-cli', '--raw', *options],
                                       text=True, timeout=8).strip()

    def keys():
        return cli('--scan', '--pattern', f'*:userCache:v1:{args.member_name}').splitlines()

    def display(port):
        return ok(post(port, '/arte/rbac/user/getUserByName', {'userName': args.member_name}, owner))

    def profile_selects():
        return int(sql("""SELECT COUNT(*) FROM mysql.general_log
            WHERE SUBSTRING_INDEX(user_host,'[',1)='arte' AND command_type IN ('Query','Execute')
              AND LOWER(CONVERT(argument USING utf8mb4)) LIKE
                  'select id, user_name, status, mobile, email, description,%';"""))

    def cold_refill():
        assert not keys()
        before = profile_selects()
        clients_ready = Barrier(8)

        def request(index):
            clients_ready.wait(timeout=5)
            return display((a, b)[index % 2])

        with ThreadPoolExecutor(max_workers=8) as clients:
            profiles = list(clients.map(request, range(8)))
        assert profiles[0] is not None and profiles[0]['userName'] == args.member_name
        assert all(profile == profiles[0] for profile in profiles)
        current_keys = keys()
        assert len(current_keys) == 1, ('display key count', len(current_keys), profile_selects() - before)
        key, = current_keys
        assert int(cli('PTTL', key)) > 0
        assert profile_selects() - before == 1
        return profiles[0]

    condition = """event_type='CACHE_INVALIDATE' AND state=2 AND published_at IS NOT NULL
        AND lease_token IS NULL AND JSON_UNQUOTE(JSON_EXTRACT(event,'$.attributes.cacheName'))='userCache'"""

    def completed_ids():
        return set(sql(f'SELECT id FROM arte_platform_outbox WHERE {condition};').splitlines())

    assert re.fullmatch(r'[a-zA-Z0-9_-]{1,64}', args.member_name)
    sql("SET GLOBAL log_output='TABLE'; SET GLOBAL general_log=ON;")
    try:
        for key in keys():
            assert cli('DEL', key) == '1'
        first = cold_refill()
        old_events = completed_ids()
        changed = 'redis-refill-' + uuid.uuid4().hex[:10]
        assert ok(post(a, '/arte/rbac/user/updateUser', {'id': first['id'], 'description': changed}, owner)) is True
        event_id, = wait(lambda: (completed_ids() - old_events) if not keys() else None,
                         'The profile cache invalidation did not finish', seconds=20)
        assert cold_refill()['description'] == changed

        # Repeat delivery of the same event in the isolated fixture, without rerunning the write.
        event = WORKSPACE['sql_value'](event_id)
        attempts = int(sql(f'SELECT attempts FROM arte_platform_outbox WHERE id={event};'))
        row_version = ("SELECT row_version FROM arte_rbac_user WHERE "
                       f"user_name={WORKSPACE['sql_value'](args.member_name)} COLLATE utf8mb4_unicode_ci;")
        version = sql(row_version)
        sql(f"""UPDATE arte_platform_outbox SET state=0, available_at=UTC_TIMESTAMP(6), published_at=NULL
                WHERE id={event} AND {condition};""")
        wait(lambda: event_id in completed_ids() and not keys(), 'Repeated invalidation did not finish', seconds=20)
        assert int(sql(f'SELECT attempts FROM arte_platform_outbox WHERE id={event};')) == attempts + 1
        assert cold_refill()['description'] == changed
        assert sql(row_version) == version and completed_ids() - old_events == {event_id}
    finally:
        sql('SET GLOBAL general_log=OFF;')
    return {'concurrent_queries_each_round': 8, 'database_profile_loads_by_round': [1, 1, 1],
            'invalidation_event_replayed': True, 'business_version_unchanged_on_replay': True}


def fixed_revision(args, owner, member):
    a, b = args.instance_a, args.instance_b
    post, ok = WORKSPACE['post'], WORKSPACE['successful']
    checked = SEARCH['checked']
    mysql = WORKSPACE['isolated_service'](args.compose_project, 'mysql')
    run = 'fixed-' + uuid.uuid4().hex[:12]
    scope = ok(post(a, '/arte/workspace/createWorkspace', {'tenantId': args.tenant_id, 'name': run},
                    owner, run + '-space'))['value']['scope']
    invitation = ok(post(a, '/arte/workspace/inviteWorkspaceMember', {'scope': scope, 'expectedWorkspaceVersion': 0,
                                                                    'targetSubjectId': args.member_subject_id, 'role': 2},
                         owner, run + '-invite'))['value']['invitationId']
    ok(post(b, '/arte/workspace/acceptWorkspaceInvitation', {'invitationId': invitation, 'expectedInvitationVersion': 0},
            member, run + '-accept'))

    def article(port, endpoint, body, token, key=None):
        return post(port, '/arte/article/' + endpoint, body, token, key)

    def write(port, endpoint, body, stage):
        receipt = ok(article(port, endpoint, body, owner, f'{run}-{stage}'))
        assert receipt['status'] == 1 and receipt['delivery'] == 0
        return receipt['value']

    def document(text):
        return SEARCH['document'](text, text)

    original, changed = run + '-original', run + '-changed'
    created = write(a, 'articles/create', {'scope': scope, 'title': original, 'document': document(original)}, 'create')
    target = {'scope': scope, 'articleId': created['articleId']}
    acl_target = {'scope': scope, 'resource': {'tenantId': scope['tenantId'], 'type': 'article',
                                               'resourceId': target['articleId']}}
    original_request = {'target': target, 'revisionNo': created['revisionNo']}
    checked(article(b, 'revisions/get', original_request, member), 404, 'NOT_FOUND')

    def grant(port, stage):
        acl = ok(article(port, 'sharing/restrictions/preview', target, owner))
        return write(port, 'sharing/grant', {'target': acl_target, 'expectedAclVersion': acl['aclVersion'],
                                             'recipient': {'kind': 'SUBJECT', 'value': args.member_subject_id},
                                             'actions': ['article:read']}, stage)

    def stored():
        by_id = WORKSPACE['sql_value'](target['articleId'])
        return [line.split('\t') for line in mysql_text(mysql, f"""
            SELECT revision_no, LOWER(SHA2(canonical_json,256)), LOWER(SHA2(metadata_snapshot,256))
            FROM arte_article_revision WHERE article_id={by_id} ORDER BY revision_no;
            """).splitlines()]

    granted = grant(a, 'grant')
    first = ok(article(b, 'revisions/get', original_request, member))
    assert first['summary']['title'] == original and first['document']['schemaVersion'] == 'article-tiptap-v1'
    assert original in first['document']['canonicalJson']
    title, summary = run + '-historical-title', run + '-historical-summary'
    with_metadata = write(a, 'articles/updateMetadata', {'target': target, 'expectedVersion': created['articleVersion'],
                                                        'title': title, 'metadata': {'summary': summary}}, 'metadata')
    historical_request = {'target': target, 'revisionNo': with_metadata['revisionNo']}
    historical = ok(article(b, 'revisions/get', historical_request, member))
    assert with_metadata['revisionNo'] == created['revisionNo'] + 1
    assert historical['summary']['title'] == title and historical['metadata']['summary'] == summary
    assert historical['document'] == first['document'] and first['metadata'].get('summary') != summary

    saved = write(b, 'articles/save', {'scope': scope, 'articleId': target['articleId'],
                                     'expectedVersion': with_metadata['articleVersion'], 'reason': 'MANUAL_SAVE',
                                     'title': changed, 'document': document(changed)}, 'save-on-b')
    newest = {'target': target, 'revisionNo': saved['revisionNo']}
    assert saved['revisionNo'] == with_metadata['revisionNo'] + 1
    live = ok(article(a, 'revisions/get', newest, member))
    assert live['summary']['title'] == changed and changed in live['document']['canonicalJson']
    assert ok(article(b, 'revisions/get', original_request, member)) == first
    assert ok(article(b, 'revisions/get', historical_request, member)) == historical
    checked(article(b, 'revisions/get', {**newest, 'revisionNo': saved['revisionNo'] + 1}, member), 404, 'NOT_FOUND')
    rows = stored()
    assert [int(row[0]) for row in rows] == [created['revisionNo'], with_metadata['revisionNo'], saved['revisionNo']]
    for row, revision in zip(rows, (first, historical, live)):
        assert row[1] == hashlib.sha256(revision['document']['canonicalJson'].encode()).hexdigest()
    assert rows[0][2] != rows[1][2]

    permission, = granted['grants']
    write(a, 'sharing/revoke', {'target': acl_target, 'expectedAclVersion': granted['aclVersion'],
                               'grantId': permission['id'], 'expectedGrantVersion': permission['version']}, 'revoke')
    for request in (historical_request, original_request, newest):
        checked(article(b, 'revisions/get', request, member), 404, 'NOT_FOUND')
    assert ok(post(b, WORKSPACE['GET'], {'scope': scope}, member))['scope'] == scope
    assert ok(article(b, 'revisions/get', historical_request, owner)) == historical
    assert stored() == rows

    grant(b, 'restore')
    for request, revision in zip((original_request, historical_request, newest), (first, historical, live)):
        assert ok(article(a, 'revisions/get', request, member)) == revision
    assert stored() == rows
    return {'revision_numbers': [int(row[0]) for row in rows], 'document_sha256': [row[1] for row in rows],
            'historical_summary_body_and_schema_preserved': True, 'writes_read_in_both_directions': True,
            'first_historical_read_after_revocation': 404, 'all_member_revision_reads_denied': True,
            'member_workspace_access_and_owner_history_preserved': True, 'same_session_restored': True,
            'mysql_rows_unchanged_by_revocation_and_restoration': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    scenarios = {'access': access, 'commands': commands, 'cache': cache, 'fixed-revision': fixed_revision}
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
