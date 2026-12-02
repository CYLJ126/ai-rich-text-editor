#!/usr/bin/env python3
"""验证文章授权、发布修订与匿名链接凭据的跨实例生效。"""

import argparse
from datetime import datetime, timedelta, timezone
from http.client import HTTPConnection
from http.cookies import SimpleCookie
import json
import os
from pathlib import Path
import uuid


def exchange(port, path, status, body=None, bearer=None, key=None, cookie=None):
    headers = {}
    if body is not None:
        headers['Content-Type'] = 'application/json'
    if bearer:
        headers['Authorization'] = f'Bearer {bearer}'
    if key:
        headers['Idempotency-Key'] = key
    if cookie:
        headers['Cookie'] = cookie
    connection = HTTPConnection('127.0.0.1', port, timeout=25)
    try:
        connection.request('GET' if body is None else 'POST', '/arte/' + path,
                           None if body is None else json.dumps(body).encode(), headers)
        with connection.getresponse() as response:
            assert response.status == status, (path.rsplit('/', 1)[-1], response.status, status)
            return response.read(), response.getheader('Set-Cookie')
    finally:
        connection.close()


def applied(receipt):
    assert receipt['status'] == 1 and receipt['delivery'] == 0
    return receipt['value']


def document(marker):
    return {'schemaVersion': 'article-tiptap-v1', 'json': {'type': 'doc', 'content': [
        {'type': 'paragraph', 'attrs': {'nodeId': marker}, 'content': [{'type': 'text', 'text': marker}]},
    ]}}


def exercise(a, b, scope, owner, guest, guest_id):
    run = uuid.uuid4().hex
    original = 'prior' + run
    newest = 'current' + run

    def command(path, body, operation, port=a):
        response, _ = exchange(port, 'article/' + path, 200, body, owner, f'{run}-{operation}')
        envelope = json.loads(response)
        assert envelope['success'], envelope.get('code')
        return envelope['data']

    def private_read(token, status):
        exchange(b, 'article/articles/get', status, target, token)

    def content(path, marker, forbidden=None, cookie=None):
        data, _ = exchange(b, 'article-public/' + path, 200, cookie=cookie)
        assert marker.encode() in data
        assert forbidden is None or forbidden.encode() not in data

    def session(port, secret):
        _, header = exchange(port, 'article-public/' + link_route + '/session', 204, {'secret': secret})
        jar = SimpleCookie(header)
        item = jar['arte_article_read']
        assert item['httponly'] and item['secure'] and item['samesite'] == 'Strict'
        assert item['path'] == '/arte/article-public/' + link_route + '/'
        return item.key + '=' + item.value

    policy = {'scope': scope, 'expectedVersion': 0, 'publicPublication': True, 'publicFollowLatest': True,
              'shareLinks': {'maxLifetime': 'PT2H', 'allowNoExpiry': False, 'followLatest': True}, 'remoteImageHosts': []}
    for level in ('tenant', 'workspace'):
        applied(command('delivery/policy/update', {**policy, 'tenant': level == 'tenant'}, 'policy-' + level))
    first = applied(command('articles/create', {'scope': scope, 'title': original, 'document': document(original)}, 'create'))
    article_id = first['articleId']
    target = {'scope': scope, 'articleId': article_id}
    source = {'scope': scope, 'resource': {'tenantId': scope['tenantId'], 'type': 'article', 'resourceId': article_id}}
    private_read(guest, 404)
    raw, _ = exchange(a, 'article/sharing/restrictions/preview', 200, target, owner)
    initial_acl = json.loads(raw)['data']['aclVersion']
    granted = applied(command('sharing/grant', {'target': source, 'expectedAclVersion': initial_acl,
                      'recipient': {'kind': 'SUBJECT', 'value': guest_id}, 'actions': ['article:read']}, 'grant'))
    private_read(guest, 200)
    grant = granted['grants'][0]
    revoked = command('sharing/revoke', {'target': source, 'expectedAclVersion': granted['aclVersion'],
                      'grantId': grant['id'], 'expectedGrantVersion': grant['version']}, 'revoke')
    assert applied(revoked) is None
    private_read(guest, 404)
    private_read(owner, 200)

    items = [{'articleId': article_id, 'revisionNo': first['revisionNo']}]
    fixed = {'source': source, 'mode': 'FIXED', 'items': items, 'expiresAt': None,
             'label': 'Handoff publication', 'allowCopy': False}
    publication = applied(command('publication/publish', fixed, 'publish')['receipt'])
    publication_route = 'publications/' + publication['id'] + '/content'
    content(publication_route, original)
    revision = applied(command('articles/save', {**target, 'expectedVersion': first['articleVersion'],
                       'reason': 'MANUAL_SAVE', 'title': newest, 'document': document(newest)}, 'save'))
    content(publication_route, original, newest)
    replacement = applied(command('publication/update', {'source': source, 'id': publication['id'],
                          'expectedVersion': publication['version'], 'mode': 'FIXED',
                          'items': [{**items[0], 'revisionNo': revision['revisionNo']}]}, 'update')['receipt'])
    assert replacement['contentGeneration'] == publication['contentGeneration'] + 1
    content(publication_route, newest, original)

    link = command('sharing/links/create', {**fixed, 'expiresAt': (datetime.now(timezone.utc) + timedelta(minutes=30)).isoformat()}, 'link')
    link_state = applied(link['receipt'])
    link_route = 'links/' + link_state['id']
    link_content = link_route + '/content'
    old_cookie = session(a, link['secret'])
    content(link_content, original, newest, old_cookie)
    link_target = {'source': source, 'id': link_state['id'], 'expectedVersion': link_state['version']}
    rotated = command('sharing/links/rotate', link_target, 'rotate')
    after_rotation = applied(rotated['receipt'])
    assert rotated['secret'] != link['secret']
    assert after_rotation['version'] == link_state['version'] + 1
    assert after_rotation['contentGeneration'] == link_state['contentGeneration']
    exchange(b, 'article-public/' + link_content, 404, cookie=old_cookie)
    exchange(b, 'article-public/' + link_route + '/session', 404, {'secret': link['secret']})
    replay = command('sharing/links/rotate', link_target, 'rotate', port=b)
    assert replay.get('secret') is None and replay['receipt']['delivery'] == 1
    for field in ('operationId', 'acceptedAt', 'completedAt', 'resultVersion', 'value'):
        assert replay['receipt'][field] == rotated['receipt'][field], field
    new_cookie = session(b, rotated['secret'])
    content(link_content, original, newest, new_cookie)

    applied(command('sharing/links/revoke', {**link_target, 'expectedVersion': after_rotation['version']}, 'link-revoke')['receipt'])
    exchange(b, 'article-public/' + link_content, 404, cookie=new_cookie)
    exchange(b, 'article-public/' + link_route + '/session', 404, {'secret': rotated['secret']})
    applied(command('publication/withdraw', {'source': source, 'id': publication['id'],
                    'expectedVersion': replacement['version']}, 'withdraw')['receipt'])
    exchange(b, 'article-public/' + publication_route, 404)
    private_read(owner, 200)
    return {'immediate_guest_grant_and_revoke_on_b': True, 'owner_read_remained_available': True,
            'fixed_revision_stable_on_b': True, 'new_revision_after_explicit_replacement': True,
            'publication_withdrawal_visible_on_b': True, 'cross_instance_link_cookie': True,
            'old_secret_and_cookie_rejected_after_rotation': True, 'rotation_replay_returned_no_secret': True,
            'new_secret_and_cookie_rejected_after_revocation': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', required=True, type=int)
    parser.add_argument('--instance-b', required=True, type=int)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--guest-subject-id', required=True)
    parser.add_argument('--evidence', required=True, type=Path)
    args = parser.parse_args()
    owner = os.environ.get('ARTE_ARTICLE_DELIVERY_OWNER_BEARER')
    guest = os.environ.get('ARTE_ARTICLE_DELIVERY_GUEST_BEARER')
    if not owner or not guest or owner == guest:
        parser.error('需要两个不同的合成用户令牌')
    if args.instance_a == args.instance_b or not 0 < min(args.instance_a, args.instance_b) <= max(args.instance_a, args.instance_b) <= 65535:
        parser.error('需要两个不同的本地实例端口')
    result = exercise(args.instance_a, args.instance_b, {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id},
                      owner, guest, args.guest_subject_id)
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('文章授权、匿名凭据及固定发布跨实例验收通过')


if __name__ == '__main__':
    main()
