#!/usr/bin/env python3
"""复跑响应式持久层剩余专项的本地双实例验收。"""
import argparse
import json
import os
from pathlib import Path
import re
import runpy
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--scenario', choices=('access',), required=True)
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
    report = {'access': access}[args.scenario](args, owner, member)
    args.evidence.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(f'{args.scenario} live cross-node acceptance passed', flush=True)


if __name__ == '__main__':
    main()
