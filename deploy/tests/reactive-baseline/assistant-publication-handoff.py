#!/usr/bin/env python3
"""用两份同版应用和回环模型验收助手试用、跨实例发布及当前权限。"""

import argparse
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
from threading import Thread
import time
import uuid


AI_CONFIGURATION_NOT_AVAILABLE = '205001'


@contextmanager
def provider():
    requests = []

    class Loopback(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def respond(self, content_type, content):
            self.send_response(200)
            self.send_header('Content-Type', content_type)
            self.send_header('Content-Length', str(len(content)))
            self.end_headers()
            self.wfile.write(content)

        def do_GET(self):
            if self.path == '/v1/models':
                self.respond('application/json', b'{"object":"list","data":[{"id":"deepseek-chat","object":"model"}]}')
            else:
                self.send_error(404)

        def do_POST(self):
            if self.path != '/v1/chat/completions':
                self.send_error(404)
                return
            body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            requests.append(body['messages'])
            result = {'id': 'assistant-handoff', 'model': 'deepseek-chat', 'choices': [
                {'index': 0, 'delta': {'role': 'assistant', 'content': 'fixture answer'}, 'finish_reason': 'stop'}],
                'usage': {'prompt_tokens': 3, 'completion_tokens': 2, 'total_tokens': 5}}
            self.respond('text/event-stream', f'data: {json.dumps(result)}\n\ndata: [DONE]\n\n'.encode())

    with ThreadingHTTPServer(('127.0.0.1', 0), Loopback) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield f'http://127.0.0.1:{server.server_port}', requests
        finally:
            server.shutdown()
            thread.join()


def http(port, endpoint, body, token, key=None, status=200):
    headers = {'Content-Type': 'application/json', 'Authorization': f'Bearer {token}'}
    if key is not None:
        headers['Idempotency-Key'] = key
    connection = HTTPConnection('127.0.0.1', port, timeout=28)
    try:
        connection.request('POST', '/arte/' + endpoint, json.dumps(body).encode(), headers)
        with connection.getresponse() as response:
            payload = json.load(response)
            assert response.status == status, (endpoint, response.status, status, payload.get('code'), payload.get('message'))
            assert payload.get('success') is (status < 300), (endpoint, payload.get('code'))
            return payload.get('data') if status < 300 else payload.get('code')
    finally:
        connection.close()


def applied(receipt):
    assert receipt['status'] == 1 and receipt['delivery'] == 0
    return receipt['value']


def replay(first, duplicate):
    assert first['delivery'] == 0 and duplicate['delivery'] == 1
    for field in ('value', 'operationId', 'status', 'resultVersion', 'acceptedAt', 'completedAt'):
        assert first[field] == duplicate[field], field


def provision_model(call, scope, origin):
    catalog = call('workspace/ai/getCatalog', {})
    if catalog['version'] == 0:
        applied(call('workspace/ai/initializeCatalog', {}, 'catalog'))
    view = call('workspace/ai/getConfiguration', {'scope': scope})
    if view['configuration'] is None:
        catalog = call('workspace/ai/getCatalog', {})
        view = applied(call('workspace/ai/prepareConfiguration', {'scope': scope,
                       'expectedWorkspaceVersion': view['workspaceVersion'], 'expectedTemplateVersion': catalog['version']}, 'prepare-space'))
    if not view['configuration']['enabled']:
        settings = view['configuration']
        applied(call('workspace/ai/updateConfiguration', {'scope': scope, 'expectedWorkspaceVersion': view['workspaceVersion'],
                     'expectedVersion': settings['version'], 'enabled': True, 'models': settings['models']}, 'enable-space'))

    egress = call('workspace/ai/getEgressPolicy', {})
    applied(call('workspace/ai/updateEgressPolicy', {'expectedVersion': egress['version'], 'origins': [origin]}, 'egress'))
    connections = call('workspace/ai/getConnections', {})
    route = next(item for item in connections['routes'] if item['providerId'] == 'deepseek' and item['protocol']['id'] == 'chat-completions-sse')
    nonce = uuid.uuid4().hex[:10]
    connection_id = 'assistant-loopback-' + nonce
    added = applied(call('workspace/ai/publishConnection', {'expectedVersion': connections['version'], 'settings': {
        'id': connection_id, 'providerId': 'deepseek', 'protocol': route['protocol'], 'endpoint': origin + '/v1',
        'connectTimeoutSeconds': 3, 'responseTimeoutSeconds': 8, 'maxResponseBytes': 8192}}, 'connection'))
    ref = next(item['reference'] for item in added['connections'] if item['reference']['id'] == connection_id)
    enabled = applied(call('workspace/ai/setConnectionVersionEnabled', {'expectedVersion': added['version'], 'reference': ref,
                      'enabled': True}, 'enable-connection'))
    plans = applied(call('workspace/ai/publishModelPlan', {'expectedVersion': enabled['version'], 'settings': {
        'id': 'assistant-plan-' + nonce, 'connection': ref, 'remoteModel': 'deepseek-chat', 'contextWindowTokens': 8192,
        'currency': 'CNY', 'inputPerMillion': '1', 'outputPerMillion': '2', 'usageReporting': True, 'toolCalls': False}}, 'plan'))
    plan = next(item for item in plans['plans'] if item['connection'] == ref)
    model = applied(call('ai/model-draft/createModelDraft', {'scope': scope, 'modelKind': 'PERSONAL', 'name': 'Assistant loopback fixture',
                         'settings': {'planRef': plan['planRef'], 'contextWindowTokens': 4096, 'maxOutputTokens': 256}}, 'draft'))
    target = {'scope': scope, 'resourceId': model['model']['resourceId']}
    applied(call('ai/model-draft/replaceModelCredential', {**target, 'expectedVersion': 0,
                 'token': 'synthetic-' + nonce, 'credentialKind': 'PERSONAL'}, 'credential'))
    validation = call('ai/model-draft/validateModelDraft', {**target, 'draftVersion': 1, 'credentialVersion': 1}, 'validation')['current']
    assert validation['state'] == 'SUCCEEDED', ('model loopback validation', validation['state'], validation.get('code'))
    print('回环模型凭据验证通过', flush=True)
    version = applied(call('ai/model-resource/publishModel', {**target, 'expectedVersion': model['model']['version'],
                           'draftVersion': 1, 'credentialVersion': 1, 'validationId': validation['validationId'],
                           'planRef': plan['planRef'], 'catalogRevision': plans['version']}, 'model-publication'))
    space = call('workspace/ai/getConfiguration', {'scope': scope})
    applied(call('workspace/ai/updateConfiguration', {'scope': scope, 'expectedWorkspaceVersion': space['workspaceVersion'],
                 'expectedVersion': space['configuration']['version'], 'enabled': True,
                 'models': [{'resourceId': target['resourceId'], 'binding': version['binding']}]}, 'select-model'))
    rules = call('workspace/ai/getBudgetRules', {'scope': scope})
    applied(call('workspace/ai/updateBudgetRules', {'scope': scope, 'expectedWorkspaceVersion': rules['workspaceVersion'],
                 'expectedRuleVersion': rules['configuration']['version'], 'rules': [{'rate': plan['rate'],
                 'limit': {'amount': '10', 'currency': 'CNY'}}]}, 'budget-rule'))
    chosen = {**target, 'binding': version['binding']}
    readiness = call('ai/model-resource/getModelUsagePreparation', chosen)
    assert readiness['state'] in ('PREPARABLE', 'READY'), (readiness['state'], readiness['reason'])
    prepared = applied(call('ai/model-resource/prepareModelUsage', chosen, 'budget-prepare'))
    assert prepared['state'] == 'READY' and len(prepared['budgetRefs']) == 1, (prepared['state'], prepared.get('reason'))
    print('回环模型已发布并准备预算', flush=True)
    return {'binding': version['binding'], 'capability': version['capability'], 'budgetRef': prepared['budgetRefs'][0],
            'maxInputTokens': 2048, 'generationOptions': {'maxOutputTokens': 64, 'stopSequences': []}, 'timeoutSeconds': 25}


def mysql_read(project):
    containers = subprocess.check_output(['docker', 'ps', '-q', '--filter', f'label=com.docker.compose.project={project}',
                                          '--filter', 'label=com.docker.compose.service=mysql'], text=True, timeout=15).splitlines()
    assert len(containers) == 1
    command = ['docker', 'exec', '-i', containers[0], 'sh', '-c',
               'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u"$MYSQL_USER" --batch --skip-column-names --raw -D "$MYSQL_DATABASE"']

    def query(sql):
        return [json.loads(row) for row in subprocess.check_output(command, input=sql, text=True, timeout=15).splitlines()]

    return query


def sql_value(value):
    return "X'" + value.encode().hex() + "'"


def exercise(a, b, scope, token, origin, messages, sql):
    prefix = uuid.uuid4().hex[:12]
    scoped = {'scope': scope}

    def call(endpoint, body, key=None, port=a, status=200):
        return http(port, endpoint, body, token, f'{prefix}-{key}' if key else None, status)

    def assistant(route, body, key=None, port=a, status=200):
        return call('ai/assistant/' + route, {**scoped, **body}, key, port, status)

    def conversation(route, body, key=None, port=b, status=200):
        return call('ai/conversation/' + route, {**scoped, **body}, key, port, status)

    def finish(invocation_id, marker, port=b):
        deadline = time.monotonic() + 25
        while time.monotonic() < deadline:
            current = call('ai/invocation/getInvocationStatus', {**scoped, 'invocationId': invocation_id}, port=port)
            if current['state'] == 'SUCCEEDED' and current['budgetState'] == 'SETTLED':
                break
            assert current['state'] in ('ACCEPTED', 'QUEUED', 'RUNNING', 'SUCCEEDED'), (current['state'], current.get('error'))
            time.sleep(0.4)
        else:
            raise AssertionError(f'Fixture invocation did not finish {current["state"]}/{current["budgetState"]}')
        users = [request for request in messages if any(item['role'] == 'user' and item['content'] == marker for item in request)]
        assert len(users) == 1, ('provider request count', marker, len(users))
        return [item['content'] for item in users[0] if item['role'] == 'system']

    model = provision_model(call, scope, origin)
    original = {'displayName': 'Fixture assistant V1', 'description': 'Cross-instance fixture',
                'systemInstruction': 'Use the first distinct instruction', 'expectedOutput': 'A short answer', 'examplePrompts': ['Example']}
    newer = {**original, 'displayName': 'Fixture assistant V2', 'systemInstruction': 'Use the second distinct instruction'}
    created = applied(assistant('createAssistant', {'content': original}, 'create'))
    target = {'assistantId': created['assistantId']}
    assert created['draftRevision'] == 1

    def assert_prompt(invocation, marker, content):
        system = finish(invocation, marker)
        assert system == [content['systemInstruction'] + '\n\n预期输出\n' + content['expectedOutput']], system

    def trial(draft, content, revision):
        marker = f'{prefix}-trial-{revision}'
        request = {**target, **model, 'draftRevision': revision, 'text': marker}
        accepted = assistant('trialAssistantDraft', request, f'trial-{revision}', status=202)
        invocation = accepted['execution']['executionId']
        assert_prompt(invocation, marker, content)
        publish_body = {**target, 'expectedVersion': draft['resourceVersion'], 'expectedRevision': revision,
                        'trialId': accepted['trialId']}
        return publish_body

    def publish(body, revision):
        first = assistant('publishAssistant', body, f'publish-{revision}')
        release = applied(first)
        assert release['chatProfile']['version'] == str(revision)
        replay(first, assistant('publishAssistant', body, f'publish-{revision}', port=b))
        return release, first['operationId']

    def listing():
        return [item['chatProfile'] for item in assistant('listUsableAssistants', {'limit': 10}, port=b)['items']
                if item['assistantId'] == target['assistantId']]

    def send(current, marker, key, status=202):
        latest = conversation('getConversation', {'conversationId': current['conversationId']})
        return call('ai/chat/turnsForChat', {**scoped, **model, 'conversationId': current['conversationId'],
                    'expectedVersion': latest['version'], 'text': marker}, key, port=b, status=status)

    body1 = trial(created, original, 1)
    release1, operation1 = publish(body1, 1)
    profile1 = release1['chatProfile']
    assert listing() == [profile1]
    creator = {'title': 'Pinned V1', 'chatProfile': profile1}
    old_chat = conversation('createConversation', creator, 'conversation-v1')
    assert old_chat['chatProfile'] == profile1
    assert conversation('createConversation', creator, 'conversation-v1', port=a)['conversationId'] == old_chat['conversationId']

    saved = applied(assistant('saveAssistantDraft', {**target, 'expectedRevision': 1, 'content': newer}, 'save-v2'))
    assert assistant('publishAssistant', {**body1, 'expectedVersion': saved['resourceVersion'], 'expectedRevision': 2},
                     'wrong-trial', status=409) == 'PLATFORM_VERSION_CONFLICT'
    body2 = trial(saved, newer, 2)
    release2, operation2 = publish(body2, 2)
    profile2 = release2['chatProfile']
    assert profile2['id'] == profile1['id'] and listing() == [profile2]
    old_query = {'conversationId': old_chat['conversationId']}
    pinned = assistant('getConversationAssistant', old_query, port=b)
    assert pinned['available'] and not pinned['disabled'] and pinned['summary']['chatProfile'] == profile1
    assert pinned['summary']['displayName'] == original['displayName']
    assert conversation('createConversation', {**creator, 'title': 'Stale'}, 'stale-v1', status=400) == AI_CONFIGURATION_NOT_AVAILABLE
    assert conversation('createConversation', creator, 'conversation-v1')['chatProfile'] == profile1
    current_chat = conversation('createConversation', {'title': 'Current V2', 'chatProfile': profile2}, 'conversation-v2')
    assert current_chat['chatProfile'] == profile2
    for number, chat, content, profile in ((1, old_chat, original, profile1), (2, current_chat, newer, profile2)):
        marker = f'{prefix}-chat-{number}'
        sent = send(chat, marker, f'send-{number}')
        assert_prompt(sent['invocationId'], marker, content)
        recorded = assistant('getInvocationAssistant', {'invocationId': sent['invocationId']}, port=a)
        assert recorded['chatProfile'] == profile and recorded['displayName'] == content['displayName']
    assert len(messages) == 4
    print('两次试用及 V1/V2 会话报文均命中各自固定指令', flush=True)

    assistant_id = sql_value(target['assistantId'])
    grants = sql(f"""SELECT JSON_OBJECT('grantId', g.id, 'grantVersion', g.version, 'aclVersion', r.acl_version, 'grant', CAST(g.payload AS JSON))
                    FROM arte_platform_resource_access r JOIN arte_platform_resource_grant g ON BINARY g.resource_key=BINARY r.resource_key
                    WHERE r.resource_type='assistant' AND BINARY r.resource_id={assistant_id};""")
    use, = [item for item in grants if item['grant']['action'] == 'assistant:use']
    access = {**scoped, 'resourceType': 'assistant', 'resourceId': target['assistantId']}
    applied(call('resource/access/revokeResourceGrant', {'target': access, 'grantId': use['grantId'],
                 'expectedAclVersion': use['aclVersion'], 'expectedGrantVersion': use['grantVersion']}, 'revoke-use'))
    historical = assistant('getConversationAssistant', old_query, port=b)
    assert not historical['available'] and not historical['disabled'] and historical['summary'] == pinned['summary']
    assert listing() == []
    assert send(old_chat, f'{prefix}-revoked', 'send-revoked', status=400) == AI_CONFIGURATION_NOT_AVAILABLE
    assert conversation('createConversation', {'title': 'After revoke', 'chatProfile': profile2},
                        'new-revoked', status=400) == AI_CONFIGURATION_NOT_AVAILABLE
    assert conversation('getConversation', old_query)['chatProfile'] == profile1 and len(messages) == 4

    applied(assistant('disableAssistant', {**target, 'expectedVersion': release2['resourceVersion']}, 'disable'))
    stopped = assistant('getConversationAssistant', old_query, port=b)
    assert stopped['disabled'] and not stopped['available'] and stopped['summary'] == historical['summary']
    assert send(current_chat, f'{prefix}-disabled', 'send-disabled', status=400) == AI_CONFIGURATION_NOT_AVAILABLE
    assert conversation('getConversation', {'conversationId': current_chat['conversationId']})['chatProfile'] == profile2
    assert len(messages) == 4

    operations = ', '.join(sql_value(item) for item in (operation1, operation2))
    counts, = sql(f"""SELECT JSON_OBJECT(
              'releases', (SELECT COUNT(*) FROM arte_ai_assistant_release WHERE BINARY assistant_id={assistant_id}),
              'receipts', (SELECT COUNT(*) FROM arte_platform_command WHERE command_type='assistant:publish' AND BINARY operation_id IN ({operations})),
              'audits', (SELECT COUNT(*) FROM arte_platform_audit WHERE action='assistant:published' AND BINARY operation_id IN ({operations})),
              'outbox', (SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type='assistant:published'
                         AND BINARY JSON_UNQUOTE(JSON_EXTRACT(event, '$.attributes.operationId')) IN ({operations})));""")
    assert counts == {'releases': 2, 'receipts': 2, 'audits': 2, 'outbox': 2}, counts
    return {'matching_trials': 2, 'fixed_conversation_versions_verified_at_provider': [1, 2], 'provider_calls': len(messages),
            'stale_new_conversation_rejected': True, 'old_creation_receipt_kept_fixed_version': True,
            'wrong_trial_revision_rejected': True, 'publication_receipts_replayed_on_b': 2, 'publication_database_counts': counts,
            'use_grant_revoked_on_a_immediately_effective_on_b': True, 'disabled_on_a_immediately_effective_on_b': True,
            'historical_conversations_remained_readable': True, 'no_provider_send_after_revocation': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', required=True, type=int)
    parser.add_argument('--instance-b', required=True, type=int)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--evidence', required=True, type=Path)
    args = parser.parse_args()
    token = os.environ.get('ARTE_ASSISTANT_HANDOFF_BEARER')
    if not token or args.instance_a == args.instance_b or not 0 < min(args.instance_a, args.instance_b) <= max(args.instance_a, args.instance_b) <= 65535:
        parser.error('需要两个不同的回环端口以及合成所有者令牌')
    with provider() as (origin, messages):
        result = exercise(args.instance_a, args.instance_b, {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id},
                          token, origin, messages, mysql_read(args.compose_project))
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('助手发布、固定版本与撤权双实例验收通过')


if __name__ == '__main__':
    main()
