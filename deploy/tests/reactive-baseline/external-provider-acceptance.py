#!/usr/bin/env python3
"""在隔离双实例验收本地附件、模型验证及资讯源。"""
import argparse
import base64
from contextlib import contextmanager
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
from threading import Thread
import traceback
import uuid


SCRIPTS = Path(__file__).resolve().parent
WORKSPACE = runpy.run_path(str(SCRIPTS / 'workspace-rename-replay.py'))
ATTACHMENT = runpy.run_path(str(SCRIPTS / 'attachment-object-handoff.py'))
CSDN_URL = 'https://cms-api.csdn.net/v1/web_home/select_content?componentIds=www-info-list-new&channel=0'
NEWS = '/arte/homePage/websiteInfo/'
PROVIDERS = {
    'deepseek': ('https://api.deepseek.com', '/v1', 'deepseek-flash', 'ARTE_EXTERNAL_DEEPSEEK_KEY'),
    'qwen': ('https://dashscope.aliyuncs.com', '/compatible-mode/v1', 'qwen-plus-2025-12-01', 'ARTE_EXTERNAL_QWEN_KEY'),
}
PIXEL = base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO/aYKsAAAAASUVORK5CYII=')


def local_attachment(first, second, scope, bearer, mysql):
    exchange, receipt, snapshot = (ATTACHMENT[name] for name in ('exchange', 'receipt', 'snapshot'))
    key = uuid.uuid4().hex
    payload = ('local-persistence-' + key).encode()
    digest = hashlib.sha256(payload).hexdigest()
    manifest = {'scope': scope, 'name': 'local.bin', 'mediaType': 'application/octet-stream',
                'size': len(payload), 'digest': digest}
    ticket = receipt(exchange(first, 'createUpload', bearer, body=manifest, key=key + '-ticket'))['value']
    params = {**scope, 'id': ticket['id']}
    complete = receipt(exchange(first, 'completeUpload', bearer, body=payload, key=key + '-ready', params=params))
    assert complete['value']['state'] == 'READY'

    def read(port):
        return exchange(port, 'read', bearer, method='GET', params=params)

    assert read(second) == (200, payload)
    replay = receipt(exchange(second, 'completeUpload', bearer, body=payload, key=key + '-ready', params=params),
                     delivery=1)
    WORKSPACE['verify_replay'](complete, replay)
    stored = snapshot(mysql, scope, ticket['id'])
    assert stored['storage'] == 'LOCAL' and stored['sizeInMySql'] == len(payload) and stored['digest'] == digest
    retired = receipt(exchange(second, 'retire', bearer, body={'scope': scope, 'id': ticket['id'],
                      'expectedVersion': complete['value']['version']}, key=key + '-retire'))
    assert retired['value']['state'] == 'RETIRED' and read(first)[0] == 404
    after = snapshot(mysql, scope, ticket['id'])
    assert after['storage'] == 'LOCAL' and after['sizeInMySql'] is None
    return {'cross_node_bytes_verified': True, 'same_receipt_replayed': True, 'retirement_visible': True}


def model_validation(first, second, scope, bearer, sql):
    successful, post = WORKSPACE['successful'], WORKSPACE['post']
    run = 'provider-' + uuid.uuid4().hex[:10]

    def config(route, body=None, key=None):
        return successful(post(first, '/arte/workspace/ai/' + route, body or {}, bearer, key))

    def draft(port, route, body, key=None):
        value = successful(post(port, '/arte/ai/model-draft/' + route, body, bearer, key))
        assert not any(secret in json.dumps(value) for secret in secrets.values())
        assert 'ciphertext' not in json.dumps(value).lower()
        return value

    secrets = {provider: os.environ[spec[3]] for provider, spec in PROVIDERS.items()}
    assert all(secrets.values()) and len(set(secrets.values())) == len(PROVIDERS)
    policy = config('getEgressPolicy')
    config('updateEgressPolicy', {'expectedVersion': policy['version'],
                                 'origins': [spec[0] for spec in PROVIDERS.values()]}, run + '-egress')

    result = {}
    for provider, (origin, path, remote_model, _) in PROVIDERS.items():
        prefix = f'{run}-{provider}'
        connections = config('getConnections')
        route = next(row for row in connections['routes']
                     if row['providerId'] == provider and row['protocol']['id'] == 'chat-completions-sse')
        published = config('publishConnection', {'expectedVersion': connections['version'], 'settings': {
            'id': prefix, 'providerId': provider, 'protocol': route['protocol'], 'endpoint': origin + path,
            'connectTimeoutSeconds': 5, 'responseTimeoutSeconds': 10, 'maxResponseBytes': 65536}},
            prefix + '-connection')['value']
        connection = next(row['reference'] for row in published['connections'] if row['reference']['id'] == prefix)
        enabled = config('setConnectionVersionEnabled', {'expectedVersion': published['version'],
                         'reference': connection, 'enabled': True}, prefix + '-enable')['value']
        plans = config('publishModelPlan', {'expectedVersion': enabled['version'], 'settings': {
            'id': prefix, 'connection': connection, 'remoteModel': remote_model, 'contextWindowTokens': 8192,
            'currency': 'CNY', 'inputPerMillion': '1', 'outputPerMillion': '2', 'usageReporting': True,
            'toolCalls': False}}, prefix + '-plan')['value']
        plan = next(row['planRef'] for row in plans['plans']
                    if row['connection'] == connection and row['remoteModel'] == remote_model)
        model = draft(first, 'createModelDraft', {'scope': scope, 'modelKind': 'PERSONAL', 'name': prefix,
                      'settings': {'planRef': plan, 'contextWindowTokens': 4096, 'maxOutputTokens': 256}}, prefix + '-draft')
        model_id = model['value']['model']['resourceId']
        target = {'scope': scope, 'resourceId': model_id}
        selected_version = 0
        proofs = {}
        try:
            for label, token in (('invalid', 'synthetic-invalid-' + uuid.uuid4().hex), ('provided', secrets[provider])):
                credential = draft(first, 'replaceModelCredential', {**target, 'expectedVersion': selected_version,
                                   'token': token, 'credentialKind': 'PERSONAL'}, prefix + '-' + label + '-credential')
                selected_version = credential['value']['version']
                validation = {**target, 'draftVersion': 1, 'credentialVersion': selected_version}
                key = prefix + '-' + label + '-validate'
                proof = draft(first, 'validateModelDraft', validation, key)
                state = proof['current']
                assert state['state'] in ('SUCCEEDED', 'FAILED')
                lookup = {'scope': scope, 'validationId': state['validationId']}
                assert draft(second, 'getModelValidation', lookup) == state
                replay = draft(second, 'validateModelDraft', validation, key)
                WORKSPACE['verify_replay'](proof['receipt'], replay['receipt'])
                assert replay['current'] == state
                proofs[label] = {'state': state['state'], 'code': state.get('code')}
        finally:
            if selected_version:
                revoked = draft(second, 'revokeModelCredential', {**target, 'expectedVersion': selected_version},
                                prefix + '-revoke')
                assert revoked['value']['state'] == 'REVOKED'
                identifier = WORKSPACE['sql_value'](model_id)
                assert sql(f"""SELECT COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.ciphertext')),'null')='null'
                     FROM arte_ai_model_credential WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.resource.resourceId'))={identifier};""") == '1'
        result[provider] = {**proofs, 'credential_revoked': True, 'remote_model': remote_model}
    return result


@contextmanager
def news_fixture():
    class Feed(BaseHTTPRequestHandler):
        healthy = False
        requests = []

        def log_message(self, *_):
            pass

        def do_GET(self):
            if self.path == '/logo':
                status, body, content_type = 200, PIXEL, 'image/png'
            else:
                status = 200 if self.healthy else 503
                body = json.dumps({'code': 200, 'data': {'www-info-list-new': {'info': {'list': [
                    {'url': 'https://example.invalid/fixture', 'title': 'Recovery fixture', 'summary': 'Synthetic news'}
                ]}}}}).encode()
                content_type = 'application/json'
                self.requests.append(status)
            self.send_response(status)
            self.send_header('Content-Type', content_type)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    with ThreadingHTTPServer(('127.0.0.1', 0), Feed) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield f'http://127.0.0.1:{server.server_port}', Feed
        finally:
            server.shutdown()
            thread.join()


def news(first, second, bearer, sql):
    successful, post = WORKSPACE['successful'], WORKSPACE['post']
    sql("UPDATE arte_home_website_info SET website_status=0 WHERE id <> 2;")
    source = WORKSPACE['sql_value'](CSDN_URL)
    sql(f"""DELETE FROM arte_home_website_info WHERE id=2;
        INSERT INTO arte_home_website_info (id, name, module, type, website_order, website_status,
            logo_url, module_url, request_type, resolve_type, information_url, formatter, data_path,
            field_mapping, condition_path, condition_value, request_headers, logo_request_headers, request_body, proxy)
        VALUES (2, 'CSDN', '资讯头条', 'technology', 1, 1,
            'https://img-home.csdnimg.cn/images/20201124032511.png', 'https://www.csdn.net/', 'GET', 'json',
            {source}, NULL, '/data/www-info-list-new/info/list', 'url||url,title||title,summary||summary',
            'code', '200', NULL, NULL, NULL, 0);""")

    def refresh():
        assert successful(post(first, NEWS + 'refreshNews', {}, bearer)) is True

    def titles():
        sites = successful(post(second, NEWS + 'listWebsiteNews', {'tagName': '技术'}, bearer))
        return [item['title'] for site in sites if site['name'] == 'CSDN' for item in site['newsList']]

    refresh()
    real = titles()
    result = {'real_csdn_records_cross_node': len(real)}
    with news_fixture() as (origin, feed):
        try:
            feed_url = WORKSPACE['sql_value'](origin + '/feed')
            logo_url = WORKSPACE['sql_value'](origin + '/logo')
            sql(f"UPDATE arte_home_website_info SET information_url={feed_url}, logo_url={logo_url} WHERE id=2;")
            refresh()
            assert 503 in feed.requests
            assert titles() == real
            feed.healthy = True
            refresh()
            assert 200 in feed.requests
            assert titles() == ['Recovery fixture']
            result['isolated_503_and_recovery'] = True
        finally:
            sql(f"""UPDATE arte_home_website_info SET information_url={source},
                logo_url='https://img-home.csdnimg.cn/images/20201124032511.png' WHERE id=2;""")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-a', type=int, required=True)
    parser.add_argument('--instance-b', type=int, required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if args.instance_a == args.instance_b or not all(0 < port <= 65535 for port in (args.instance_a, args.instance_b)):
        parser.error('需要两个不同的回环实例端口')
    if not re.fullmatch(r'arte-s13-external-[0-9]{14}', args.compose_project):
        parser.error('需要本演练专用的隔离 Compose 项目')
    bearer = os.environ.get('ARTE_EXTERNAL_OWNER_BEARER')
    if not bearer or not all(os.environ.get(spec[3]) for spec in PROVIDERS.values()):
        parser.error('需要从验收进程的环境注入合成会话和模型测试密钥')
    mysql = WORKSPACE['isolated_service'](args.compose_project, 'mysql')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}

    def sql(statement):
        return subprocess.check_output(WORKSPACE['mysql_command'](mysql), input=statement, text=True, timeout=15).strip()

    checks = {
        'local_attachment': lambda: local_attachment(args.instance_a, args.instance_b, scope, bearer, mysql),
        'models': lambda: model_validation(args.instance_a, args.instance_b, scope, bearer, sql),
        'news': lambda: news(args.instance_a, args.instance_b, bearer, sql),
    }
    evidence = {}
    for name, check in checks.items():
        try:
            evidence[name] = check()
        except (AssertionError, OSError, StopIteration, KeyError, subprocess.SubprocessError) as error:
            trace = traceback.extract_tb(error.__traceback__)
            failure = {'test_error': type(error).__name__, 'location': [
                f'{frame.name}:{frame.lineno}' for frame in trace if frame.filename == __file__
            ]}
            if len(error.args) == 1 and isinstance(error.args[0], tuple) and len(error.args[0]) == 2:
                status, code = error.args[0]
                if isinstance(status, int) and isinstance(code, str) and re.fullmatch(r'[A-Z][A-Z0-9_]{0,80}', code):
                    failure['http'], failure['code'] = status, code
            evidence[name] = failure
        args.evidence.write_text(json.dumps(evidence, indent=2) + '\n', encoding='utf-8')
        print(name, evidence[name], flush=True)
    complete = ('cross_node_bytes_verified' in evidence['local_attachment']
                and evidence['news'].get('real_csdn_records_cross_node', 0) > 0
                and evidence['news'].get('isolated_503_and_recovery')
                and all(evidence['models'].get(provider, {}).get('provided', {}).get('code') == 'MODEL_FOUND'
                        and evidence['models'][provider]['invalid']['code'] == 'AUTHENTICATION_FAILED'
                        for provider in PROVIDERS))
    if not complete:
        raise SystemExit('One or more external or local acceptance paths are unverified')


if __name__ == '__main__':
    main()
