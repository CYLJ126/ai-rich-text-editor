#!/usr/bin/env python3
"""验证模型草稿凭据撤销后，另一实例立即拒绝使用原版本。"""

import argparse
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import secrets
import uuid


def exercise(a, b, scope, model_id, bearer):
    secret = 'synthetic-handoff-' + secrets.token_hex(16)
    run = uuid.uuid4().hex
    target = {'scope': scope, 'resourceId': model_id}

    def request(port, route, fields=None, operation=None, expected=200, code=None):
        headers = {'Content-Type': 'application/json', 'Authorization': f'Bearer {bearer}'}
        if operation:
            headers['Idempotency-Key'] = f'{run}-{operation}'
        connection = HTTPConnection('127.0.0.1', port, timeout=25)
        try:
            connection.request('POST', '/arte/ai/model-draft/' + route,
                               json.dumps({**target, **(fields or {})}).encode(), headers)
            with connection.getresponse() as response:
                raw = response.read()
                value = json.loads(raw)
                assert response.status == expected and value['success'] == (expected == 200), (route, response.status, value.get('code'))
                assert code is None or value.get('code') == code, (route, value.get('code'))
                assert secret.encode() not in raw and b'ciphertext' not in raw.lower(), 'A response disclosed credential material'
                return value.get('data')
        finally:
            connection.close()

    initial = request(b, 'getModelDraft')
    assert initial['credential']['version'] == 0
    credential = request(a, 'replaceModelCredential', {'expectedVersion': 0, 'token': secret, 'credentialKind': 'PERSONAL'}, 'add')
    assert credential['status'] == 1 and credential['delivery'] == 0
    live = request(b, 'getModelDraft')['credential']
    assert live['version'] == 1 and live['state'] == 'CONFIGURED'

    revoked = request(a, 'revokeModelCredential', {'expectedVersion': 1}, 'revoke')
    assert revoked['status'] == 1 and revoked['delivery'] == 0
    assert revoked['value']['version'] == 2 and revoked['value']['state'] == 'REVOKED'
    after = request(b, 'getModelDraft')['credential']
    assert after['version'] == 2 and after['state'] == 'REVOKED'
    request(b, 'validateModelDraft', {'draftVersion': initial['draft']['version'], 'credentialVersion': 1}, 'rejected',
            expected=403, code='PLATFORM_ACCESS_DENIED')
    replay = request(b, 'revokeModelCredential', {'expectedVersion': 1}, 'revoke')
    assert replay['delivery'] == 1
    for field in ('value', 'operationId', 'resultVersion', 'acceptedAt', 'completedAt', 'status'):
        assert replay[field] == revoked[field], field
    return {'b_read_configured_credential_version': 1, 'b_read_revoked_credential_version': 2,
            'old_credential_validation_rejected_on_b': True, 'revocation_receipt_replayed_on_b': True,
            'credential_material_absent_from_responses': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', required=True, type=int)
    parser.add_argument('--instance-b', required=True, type=int)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--model-id', required=True)
    parser.add_argument('--evidence', required=True, type=Path)
    args = parser.parse_args()
    bearer = os.environ.get('ARTE_MODEL_HANDOFF_BEARER')
    if not bearer or args.instance_a == args.instance_b or not 0 < min(args.instance_a, args.instance_b) <= max(args.instance_a, args.instance_b) <= 65535:
        parser.error('需要两个不同的回环端口和 ARTE_MODEL_HANDOFF_BEARER 中的合成所有者令牌')
    result = exercise(args.instance_a, args.instance_b, {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id},
                      args.model_id, bearer)
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('模型凭据撤销跨实例验收通过')


if __name__ == '__main__':
    main()
