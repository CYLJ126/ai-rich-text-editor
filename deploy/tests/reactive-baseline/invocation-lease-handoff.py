#!/usr/bin/env python3
"""验收已发送的调用在 Worker 租约到期后的接管、迟到隔离和预算状态。"""

import argparse
from contextlib import contextmanager
from decimal import Decimal
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
from threading import Event, Thread
import time
import uuid


@contextmanager
def provider(invocation_id):
    arrived = Event()
    release = Event()
    abort = Event()
    calls = []

    class Endpoint(BaseHTTPRequestHandler):
        def do_POST(self):
            if self.path != '/generate':
                self.send_error(404)
                return
            body = self.rfile.read(int(self.headers['Content-Length'])).decode()
            calls.append(body)
            if body != invocation_id:
                self.send_error(400)
                return
            arrived.set()
            if not release.wait(48):
                self.send_error(504)
                return
            if abort.is_set():
                self.send_error(503)
                return
            payload = b'late-response'
            self.send_response(200)
            self.send_header('Content-Length', str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *_):
            pass

    with ThreadingHTTPServer(('127.0.0.1', 0), Endpoint) as endpoint:
        thread = Thread(target=endpoint.serve_forever, daemon=True)
        thread.start()
        try:
            yield endpoint.server_port, arrived, release, calls
        finally:
            abort.set()
            release.set()
            endpoint.shutdown()
            thread.join()


def isolated_mysql(project):
    result = subprocess.check_output(['docker', 'ps', '-q', '--filter', f'label=com.docker.compose.project={project}',
                                     '--filter', 'label=com.docker.compose.service=mysql'], text=True, timeout=15).splitlines()
    assert len(result) == 1, 'Expected a dedicated MySQL fixture service'
    return result[0]


def snapshot(container, invocation_id):
    invocation = f"CONVERT(X'{invocation_id.encode().hex()}' USING utf8mb4)"
    query = f"""
        SELECT JSON_OBJECT(
            'state', JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.state')),
            'error', JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.error.code')),
            'attempts', (SELECT COUNT(*) FROM arte_ai_attempt t WHERE BINARY t.invocation_key=BINARY i.id_key),
            'attemptFence', JSON_EXTRACT(t.workspace_snapshot, '$.body.fencingToken'),
            'dispatch', JSON_UNQUOTE(JSON_EXTRACT(t.workspace_snapshot, '$.body.dispatch')),
            'reservation', JSON_UNQUOTE(JSON_EXTRACT(r.workspace_snapshot, '$.body.state')),
            'held', JSON_UNQUOTE(JSON_EXTRACT(a.workspace_snapshot, '$.body.held.amount')),
            'charged', JSON_UNQUOTE(JSON_EXTRACT(a.workspace_snapshot, '$.body.charged.amount')),
            'settlements', (SELECT COUNT(*) FROM arte_ai_settlement s WHERE BINARY s.reservation_key=BINARY r.id_key),
            'evidence', (SELECT MAX(evidence_kind) FROM arte_ai_settlement s WHERE BINARY s.reservation_key=BINARY r.id_key),
            'events', (SELECT COUNT(*) FROM arte_ai_event e WHERE BINARY e.invocation_key=BINARY i.id_key),
            'results', (SELECT COUNT(*) FROM arte_ai_result f WHERE BINARY f.invocation_key=BINARY i.id_key),
            'eventAcks', (SELECT COUNT(*) FROM arte_ai_outbox n WHERE BINARY n.invocation_key=BINARY i.id_key AND n.kind='EVENT' AND n.delivered=1),
            'permits', (SELECT COUNT(*) FROM arte_ai_scheduling_permit p WHERE BINARY p.message_key=BINARY o.message_key),
            'outboxFence', o.token, 'worker', o.worker_id, 'delivered', o.delivered, 'leaseUntil', o.lease_until,
            'leaseActive', o.lease_until > TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000)
        FROM arte_ai_outbox o JOIN arte_ai_invocation i ON BINARY i.id_key=BINARY o.invocation_key
        JOIN arte_ai_attempt t ON BINARY t.invocation_key=BINARY i.id_key AND t.attempt_number=1
        JOIN arte_ai_reservation r ON BINARY r.invocation_key=BINARY i.id_key AND BINARY r.attempt_key=BINARY t.id_key
        JOIN arte_ai_account a ON BINARY a.id_key=BINARY r.account_key
        WHERE o.kind='DISPATCH' AND BINARY o.invocation_id=BINARY {invocation};
    """
    command = ['docker', 'exec', '-i', container, 'sh', '-c',
               'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u"$MYSQL_USER" --batch --skip-column-names --raw -D "$MYSQL_DATABASE"']
    return json.loads(subprocess.check_output(command, input=query, text=True, timeout=15))


def post(port, route, body, token):
    connection = HTTPConnection('127.0.0.1', port, timeout=15)
    try:
        connection.request('POST', '/arte/ai/invocation/' + route, json.dumps(body).encode(),
                           {'Content-Type': 'application/json', 'Authorization': f'Bearer {token}'})
        with connection.getresponse() as response:
            payload = json.load(response)
            assert response.status == 200 and payload['success'], (route, response.status, payload.get('code'))
            return payload['data']
    finally:
        connection.close()


def wait_for(action, directory, seconds, description):
    deadline = time.monotonic() + seconds
    error = directory / 'producer.error'
    while time.monotonic() < deadline:
        assert not error.is_file(), error.read_text() if error.is_file() else ''
        value = action()
        if value:
            return value
        time.sleep(0.35)
    raise AssertionError(description)


def exercise(instance_b, scope, account, rate, directory, mysql, token):
    invocation_id = 'lease-drill-' + uuid.uuid4().hex
    query = {'scope': scope, 'invocationId': invocation_id}
    with provider(invocation_id) as (port, arrived, release, calls):
        request = directory / 'seed.tmp'
        request.write_text('\n'.join([scope['tenantId'], scope['workspaceId'], account, invocation_id,
                                      rate[0], rate[1], str(port)]) + '\n')
        request.rename(directory / 'seed.request')
        wait_for(arrived.is_set, directory, 25, 'A never sent the provider request')
        (directory / 'pause-a').touch(exist_ok=False)
        wait_for((directory / 'paused-a').is_file, directory, 5, 'A was not suspended')
        initial = snapshot(mysql, invocation_id)
        assert initial['state'] == 'RUNNING' and initial['dispatch'] == 'MAY_HAVE_EXECUTED'
        assert initial['outboxFence'] == initial['attemptFence'] == initial['leaseActive'] == 1
        assert initial['attempts'] == 1 and initial['reservation'] == 'RESERVED' and initial['delivered'] == 0
        assert initial['worker'] == 'handoff-fixture-a' and calls == [invocation_id]

        def recovered():
            row = snapshot(mysql, invocation_id)
            return row if row['delivered'] == 1 and row['eventAcks'] == 2 else None

        final = wait_for(recovered, directory, 30, 'B did not recover and acknowledge the expired invocation')
        assert final['state'] == 'UNKNOWN' and final['error'] == 'WORKER_LEASE_EXPIRED'
        assert final['worker'].startswith('dispatch-') and final['worker'] != initial['worker']
        assert final['outboxFence'] == final['attemptFence'] == 2
        assert final['attempts'] == 1 and final['dispatch'] == initial['dispatch']
        assert final['reservation'] == 'PENDING_RECONCILIATION' and final['evidence'] == 'UNKNOWN_COST'
        assert Decimal(final['held']) == Decimal(initial['held']) == 1 and Decimal(final['charged']) == 0
        assert final['settlements'] == 1 and final['permits'] == final['results'] == 0
        assert final['events'] == 2 and calls == [invocation_id]
        status = post(instance_b, 'getInvocationStatus', query, token)
        assert status['state'] == 'UNKNOWN' and status['budgetState'] == 'PENDING_RECONCILIATION'
        page = post(instance_b, 'invocationEvent', {**query, 'afterSequence': 0, 'limit': 10}, token)
        assert [(item['sequence'], item['kind']) for item in page['events']] == [(1, 'TERMINAL'), (2, 'BUDGET_CHANGED')]

        (directory / 'resume-a').touch(exist_ok=False)
        wait_for((directory / 'resumed-a').is_file, directory, 5, 'A did not resume')
        release.set()
        done = directory / 'late.done'
        late = wait_for(lambda: done.read_text().splitlines() if done.is_file() else None,
                        directory, 12, 'Old Worker did not submit its delayed output and acknowledgement')
        assert late == ['VERSION_CONFLICT', 'LEASE_LOST', 'LEASE_LOST'], late
        assert snapshot(mysql, invocation_id) == final and calls == [invocation_id]
    return {'provider_requests': len(calls), 'attempts': final['attempts'], 'initial_outbox_fence': initial['outboxFence'],
            'recovered_outbox_fence': final['outboxFence'], 'recovered_attempt_fence': final['attemptFence'],
            'state': final['state'], 'reservation': final['reservation'], 'held_unchanged': True,
            'pending_settlement_rows': final['settlements'], 'event_acks': final['eventAcks'],
            'old_result': late[0], 'old_attempt_fence': late[1], 'old_outbox_ack': late[2]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--instance-b', required=True, type=int)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--account', required=True)
    parser.add_argument('--rate-id', required=True)
    parser.add_argument('--rate-version', required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--control', required=True, type=Path)
    parser.add_argument('--evidence', required=True, type=Path)
    args = parser.parse_args()
    token = os.environ.get('ARTE_INVOCATION_LEASE_BEARER')
    if not token or not 0 < args.instance_b <= 65535:
        parser.error('需要本地实例 B 的端口和合成所有者令牌')
    if not args.control.is_dir() or any(args.control.iterdir()):
        parser.error('需要独立且尚未运行过的控制目录')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    result = exercise(args.instance_b, scope, args.account, (args.rate_id, args.rate_version),
                      args.control, isolated_mysql(args.compose_project), token)
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('AI Worker 租约接管、迟到隔离和预算对账通过')


if __name__ == '__main__':
    main()
