#!/usr/bin/env python3
"""验证草稿保存、提交及成员撤权在另一实例上的即时可见性。"""
import argparse
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import uuid


SCRIPTS = Path(__file__).resolve().parent
WORKSPACE = runpy.run_path(str(SCRIPTS / 'workspace-rename-replay.py'))
SEARCH = runpy.run_path(str(SCRIPTS / 'search-handoff.py'))


def exercise(first, second, project, scope, owner, member, member_subject):
    mysql = WORKSPACE['isolated_service'](project, 'mysql')
    post, successful = WORKSPACE['post'], WORKSPACE['successful']
    checked = SEARCH['checked']
    run = uuid.uuid4().hex[:12]

    def article(port, path, body, bearer, key=None):
        return post(port, '/arte/article/' + path, body, bearer, key)

    def write(path, body, bearer, step):
        receipt = successful(article(first, path, body, bearer, f'{run}-{step}'))
        assert receipt['status'] == 1 and receipt['delivery'] == 0
        return receipt['value']

    def document(label):
        return SEARCH['document'](label, f'{run}-{label}')

    created = write('articles/create', {'scope': scope, 'title': f'Draft visibility {run}',
                                       'document': document('formal')}, owner, 'create')
    article_id = created['articleId']
    target = {'scope': scope, 'articleId': article_id}
    resource = {'scope': scope, 'resource': {'tenantId': scope['tenantId'], 'type': 'article', 'resourceId': article_id}}
    acl = successful(article(first, 'sharing/restrictions/preview', target, owner))
    write('sharing/grant', {'target': resource, 'expectedAclVersion': acl['aclVersion'],
                            'recipient': {'kind': 'SUBJECT', 'value': member_subject},
                            'actions': ['article:read', 'article:edit']}, owner, 'grant-member')

    def drafts(token):
        rows = successful(article(second, 'drafts/list', target, token))
        return [row['draft'] for row in rows]

    def create_draft(token, label, base):
        return write('drafts/create', {'target': target, 'editorInstance': f'{run}-{label}',
                                     'baseArticleVersion': base['articleVersion'], 'baseRevision': base['revisionNo'],
                                     'document': document(label)}, token, label)

    owner_draft = create_draft(owner, 'owner', created)
    member_draft = create_draft(member, 'member', created)
    assert owner_draft['draftId'] != member_draft['draftId']
    assert drafts(owner) == [owner_draft] and drafts(member) == [member_draft]
    checked(article(second, 'drafts/get', {'target': target, 'draftId': owner_draft['draftId']}, member),
            404, 'NOT_FOUND')
    checked(article(second, 'drafts/get', {'target': target, 'draftId': member_draft['draftId']}, owner),
            404, 'NOT_FOUND')

    marker = f'updated-{run}'
    save = {'target': target, 'draftId': member_draft['draftId'], 'editorInstance': f'{run}-member',
            'expectedDraftRevision': member_draft['draftRevision'], 'baseArticleVersion': created['articleVersion'],
            'baseRevision': created['revisionNo'], 'document': document(marker)}
    saved = write('drafts/save', save, member, 'save-member')
    assert saved['draftRevision'] == member_draft['draftRevision'] + 1
    assert drafts(member) == [saved] and drafts(owner) == [owner_draft]
    member_detail = successful(article(second, 'drafts/get', {'target': target, 'draftId': saved['draftId']}, member))
    assert member_detail['draft'] == saved and marker in json.dumps(member_detail['document'])

    commit = {'target': target, 'draftId': saved['draftId'], 'expectedDraftRevision': saved['draftRevision'],
              'expectedArticleVersion': created['articleVersion']}
    committed = write('drafts/commit', commit, member, 'commit-member')
    assert committed['revisionNo'] == created['revisionNo'] + 1
    assert drafts(member) == [] and drafts(owner) == [owner_draft]
    terminal = successful(article(second, 'drafts/get', {'target': target, 'draftId': saved['draftId']}, member))
    assert terminal['draft']['state'] == 'COMMITTED'
    assert terminal['draft']['draftRevision'] == saved['draftRevision'] + 1
    formal = successful(article(second, 'articles/get', target, member))
    assert formal['article']['revisionNo'] == committed['revisionNo'] and marker in json.dumps(formal['document'])

    retained = create_draft(member, 'retained', committed)
    assert drafts(member) == [retained]
    signed_in = successful(post(second, '/arte/auth/onlineInfo', {}, member))
    membership = WORKSPACE['workspace_member'](first, scope, owner, member_subject)
    workspace = successful(post(first, WORKSPACE['GET'], {'scope': scope}, owner))

    def persisted():
        statement = f"""
            SELECT JSON_OBJECT('id', id, 'subject', subject_id, 'version', draft_revision, 'state', state)
            FROM arte_article_draft WHERE tenant_id={WORKSPACE['sql_value'](scope['tenantId'])}
              AND workspace_id={WORKSPACE['sql_value'](scope['workspaceId'])}
              AND article_id={WORKSPACE['sql_value'](article_id)} ORDER BY id;
        """
        rows = subprocess.check_output(WORKSPACE['mysql_command'](mysql), input=statement,
                                       text=True, timeout=15).splitlines()
        return {row['id']: row for row in map(json.loads, rows)}

    before = persisted()
    assert set(before) == {owner_draft['draftId'], saved['draftId'], retained['draftId']}
    assert before[saved['draftId']]['state'] == 'COMMITTED'
    assert before[retained['draftId']] == {'id': retained['draftId'], 'subject': member_subject,
                                           'version': retained['draftRevision'], 'state': 'EDITING'}
    assert before[owner_draft['draftId']]['subject'] != member_subject

    revoked = WORKSPACE['remove_member'](first, scope, owner, membership, workspace['version'])
    assert revoked['status'] == 1 and revoked['delivery'] == 0
    # Do not prime the second node with any other read after A's successful removal.
    denied = article(second, 'drafts/list', target, member)
    checked(denied, 404, 'NOT_FOUND')
    assert signed_in['userName'] == successful(post(second, '/arte/auth/onlineInfo', {}, member))['userName']
    assert drafts(owner) == [owner_draft]
    assert persisted() == before

    return {'private_drafts_isolated_on_b': True, 'foreign_draft_ids_hidden': True,
            'saved_draft_revision_seen_on_first_read': saved['draftRevision'],
            'committed_draft_hidden_from_list': True, 'formal_revision_visible_on_b': committed['revisionNo'],
            'first_list_after_workspace_revocation': {'http': denied[0], 'code': denied[1]['code']},
            'original_session_still_valid': True, 'remaining_author_draft_visible': True,
            'draft_rows_preserved_after_revocation': len(before)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', type=int, required=True)
    parser.add_argument('--instance-b', type=int, required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--member-subject-id', required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if args.instance_a == args.instance_b or not all(0 < port <= 65535 for port in (args.instance_a, args.instance_b)):
        parser.error('需要两个不同的回环实例端口')
    if not re.fullmatch(r'arte-s13-draft-visibility-[0-9]{14}', args.compose_project):
        parser.error('需要本演练专用的隔离 Compose 项目')
    owner = os.environ.get('ARTE_DRAFT_LIST_OWNER_BEARER')
    member = os.environ.get('ARTE_DRAFT_LIST_MEMBER_BEARER')
    if not owner or not member or owner == member:
        parser.error('需要不同的合成空间所有者和成员会话')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    report = exercise(args.instance_a, args.instance_b, args.compose_project, scope, owner, member, args.member_subject_id)
    args.evidence.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print('Cross-instance draft ownership, save, commit and immediate revocation passed', flush=True)


if __name__ == '__main__':
    main()
