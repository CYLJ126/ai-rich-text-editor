#!/usr/bin/env python3
"""以本地入口、遥测和告警接收器验证双实例混合负载及摘流。"""
import argparse
from concurrent.futures import ThreadPoolExecutor, wait
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from itertools import cycle
import json
import math
import os
from pathlib import Path
import runpy
import subprocess
from threading import Lock, Thread
import time
import uuid


SCRIPTS = Path(__file__).resolve().parent
SEARCH = runpy.run_path(str(SCRIPTS / 'search-handoff.py'))
WORKSPACE = runpy.run_path(str(SCRIPTS / 'workspace-rename-replay.py'))
FALLBACK_CODE = 'INDEX_NOT_READY'
WRITES_PER_SECOND = 4
SEARCHES_PER_SECOND = 8
ALERT_PATH = '/_fixture/alerts'


@contextmanager
def ingress(current, rollback):
    targets = {'current': current, 'rollback': rollback}
    active = cycle(targets)
    lock = Lock()
    alerts = []

    def detach():
        nonlocal active
        with lock:
            active = cycle(('rollback',))

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def reply(self, status, body, node=None):
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            if node:
                self.send_header('X-Fixture-Node', node)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_POST(self):
            body = self.rfile.read(int(self.headers['Content-Length']))
            if self.path == ALERT_PATH:
                message = json.loads(body)
                assert message['state'] in ('firing', 'resolved')
                with lock:
                    alerts.append(message)
                self.reply(200, b'{}')
                return
            assert self.path.startswith('/arte/')
            with lock:
                node = next(active)
            upstream = HTTPConnection('127.0.0.1', targets[node], timeout=15)
            try:
                headers = {name: self.headers[name] for name in ('Content-Type', 'Authorization', 'Idempotency-Key')
                           if name in self.headers}
                upstream.request('POST', self.path, body, headers)
                with upstream.getresponse() as response:
                    self.reply(response.status, response.read(), node)
            finally:
                upstream.close()

    class Relay(ThreadingHTTPServer):
        request_queue_size = 64

    with Relay(('127.0.0.1', 0), Handler) as relay:
        thread = Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        try:
            yield relay.server_port, detach, alerts
        finally:
            relay.shutdown()
            thread.join()


def post(port, path, body, bearer=None, key=None):
    headers = {'Content-Type': 'application/json'}
    if bearer:
        headers['Authorization'] = f'Bearer {bearer}'
    if key:
        headers['Idempotency-Key'] = key
    connection = HTTPConnection('127.0.0.1', port, timeout=20)
    try:
        connection.request('POST', path, json.dumps(body).encode(), headers)
        with connection.getresponse() as response:
            return response.status, json.load(response), response.getheader('X-Fixture-Node')
    finally:
        connection.close()


def percentiles(samples):
    ordered = sorted(samples)
    return {name: round(ordered[math.ceil(len(ordered) * q) - 1], 3)
            for name, q in (('p50', .5), ('p95', .95), ('p99', .99), ('max', 1))}


def telemetry(path):
    with path.open(encoding='utf-8') as log:
        return [json.loads(line) for line in log if line.endswith('\n')]


def pool_summary(path, start, end):
    rows = [sample for sample in telemetry(path) if start <= sample['epoch_ms'] <= end]
    assert rows, f'No pool samples from {path.name}'
    assert {row['pool_limit'] for row in rows} == {8}
    return {'samples': len(rows), 'limit': 8,
            **{f'peak_{field}': max(row[field] for row in rows)
               for field in ('allocated', 'acquired', 'idle', 'pending')}}


def exercise(current, rollback, scope, bearer, project, directory, seconds,
             writes_per_second=WRITES_PER_SECOND, searches_per_second=SEARCHES_PER_SECOND,
             client_limit=24, ingress_factory=ingress, ramp_rates=()):
    mysql = WORKSPACE['isolated_service'](project, 'mysql')
    verify = SEARCH['checked']
    await_result = SEARCH['await_result']
    files = {'current': directory / 'new.telemetry.jsonl', 'rollback': directory / 'old.telemetry.jsonl'}
    for path in files.values():
        await_result(lambda: path.exists() and telemetry(path), f'No telemetry in {path.name}', seconds=20)

    def mysql_sql(statement, admin=False):
        return subprocess.check_output(WORKSPACE['mysql_command'](mysql, admin=admin), input=statement,
                                       text=True, timeout=15).strip()

    def mysql_status():
        status = mysql_sql("""SHOW GLOBAL STATUS WHERE Variable_name IN
            ('Innodb_row_lock_waits', 'Innodb_row_lock_time', 'Innodb_row_lock_current_waits',
             'Threads_connected', 'Threads_running');""", admin=True)
        return {name: int(value) for name, value in (row.split('\t') for row in status.splitlines())}

    def fallback_totals():
        samples = {node: telemetry(path)[-1] for node, path in files.items()}
        return {node: row['rejected_disabled'] for node, row in samples.items()}

    run = 'capacity' + uuid.uuid4().hex[:12]
    all_writes = []
    evidence = {'window_seconds': seconds, 'writes_per_second': writes_per_second,
                'searches_per_second': searches_per_second, 'client_limit': client_limit, 'windows': {}}
    fault = directory / 'es-fault'

    with ingress_factory(current, rollback) as (entry, detach, alerts):
        def create_body(keyword):
            return {'scope': scope, 'title': keyword,
                    'document': SEARCH['document'](keyword, keyword + '-paragraph')}

        def call(prefix, route, body, key=None):
            return post(entry, f'/arte/{prefix}/{route}', body, bearer, key)

        def search(keyword):
            return call('article', 'search/query', {'workspaceFilters': [scope], 'keyword': keyword,
                                                    'mode': 'INDEXED', 'limit': 10})

        def indexed(keyword, article_id):
            status, payload, _ = search(keyword)
            if status == 503 and payload.get('code') == FALLBACK_CODE:
                return False
            page = verify((status, payload))
            return page['mode'] == 'INDEXED' and article_id in {row['article']['articleId'] for row in page['items']}

        def write(keyword):
            body = create_body(keyword)
            return call('article', 'articles/create', body, keyword)

        anchor = verify(write(run)[:2])['value']['articleId']
        await_result(lambda: indexed(run, anchor), 'Initial article was not searchable through local ingress')
        assert indexed(run, anchor), 'Second instance did not serve indexed results'

        def send_alert(state, totals):
            message = {'status': 'local-fixture', 'state': state, 'epoch_ms': time.time_ns() // 1_000_000,
                       'rejected_by_node': totals}
            assert post(entry, ALERT_PATH, message)[0] == 200

        def load(phase, nodes, expected_status, on_complete=None, rates=None):
            write_rate, search_rate = rates or (writes_per_second, searches_per_second)
            mysql_before = mysql_status()
            epoch = time.time_ns() // 1_000_000
            start = time.monotonic()
            reports = {'write': [], 'search': []}
            pending = set()
            peak_inflight = 0

            def request_at(kind, number, scheduled):
                begun = time.monotonic()
                token = f'{run}{phase}{number}'
                status, payload, node = write(token) if kind == 'write' else search(run)
                latency = (time.monotonic() - begun) * 1000
                assert node in nodes, (phase, node)
                if kind == 'write':
                    receipt = verify((status, payload))
                    assert receipt['status'] == 1 and receipt['delivery'] == 0
                    record = {'node': node, 'key': token, 'receipt': receipt}
                elif expected_status == 503:
                    verify((status, payload), 503, FALLBACK_CODE)
                    record = {'node': node}
                else:
                    page = verify((status, payload))
                    assert page['mode'] == 'INDEXED'
                    assert anchor in {row['article']['articleId'] for row in page['items']}
                    record = {'node': node}
                return kind, {**record, 'latency_ms': latency, 'http': status,
                              'client_start_delay_ms': max(0, begun - scheduled) * 1000}

            schedule = sorted((index / rate, kind, index)
                              for kind, rate in (('write', write_rate), ('search', search_rate))
                              for index in range(seconds * rate))

            def collect(completed):
                for future in completed:
                    kind, record = future.result()
                    reports[kind].append(record)
                if on_complete:
                    on_complete(reports)

            with ThreadPoolExecutor(max_workers=client_limit) as clients:
                for offset, kind, number in schedule:
                    time.sleep(max(0, start + offset - time.monotonic()))
                    completed, pending = wait(pending, timeout=0)
                    collect(completed)
                    assert len(pending) < client_limit, f'Local driver saturated during {phase} at {client_limit} in flight'
                    pending.add(clients.submit(request_at, kind, number, start + offset))
                    peak_inflight = max(peak_inflight, len(pending))
                collect(wait(pending).done)
            time.sleep(max(0, start + seconds - time.monotonic()))
            end = time.time_ns() // 1_000_000
            mysql_after = mysql_status()
            all_writes.extend(reports['write'])
            evidence['windows'][phase] = {
                'start_epoch_ms': epoch, 'end_epoch_ms': end,
                'writes_per_second': write_rate, 'searches_per_second': search_rate,
                'elapsed_ms': end - epoch, 'peak_client_inflight': peak_inflight, 'mysql': {
                    'row_lock_waits_delta': mysql_after['Innodb_row_lock_waits'] - mysql_before['Innodb_row_lock_waits'],
                    'row_lock_ms_delta': mysql_after['Innodb_row_lock_time'] - mysql_before['Innodb_row_lock_time'],
                    'connected_at_end': mysql_after['Threads_connected'],
                },
                'pool': {node: pool_summary(files[node], epoch, end) for node in nodes},
            }
            for kind, requests in reports.items():
                assert {row['node'] for row in requests} == set(nodes)
                evidence['windows'][phase][kind] = {
                    'count': len(requests), 'latency_ms': percentiles([row['latency_ms'] for row in requests]),
                    'client_start_delay_ms': percentiles([row['client_start_delay_ms'] for row in requests]),
                    'by_node': {node: sum(row['node'] == node for row in requests) for node in nodes},
                    'http': {status: sum(row['http'] == status for row in requests)
                             for status in sorted({row['http'] for row in requests})},
                }
            print(f'{phase}: {len(reports["write"])} writes, {len(reports["search"])} searches', flush=True)
            return reports['write']

        both = ('current', 'rollback')
        for index, rates in enumerate(ramp_rates, start=1):
            load(f'ramp_{index}', both, 200, rates=rates)
        load('healthy', both, 200)
        initial_totals = fallback_totals()
        assert initial_totals == {'current': 0, 'rollback': 0}

        def evaluate_alert(reports):
            if not alerts and len(reports['search']) >= 16:
                totals = fallback_totals()
                if all(totals[node] - initial_totals[node] >= 5 for node in both):
                    send_alert('firing', totals)

        fault.touch(exist_ok=False)
        try:
            mixed_writes = load('fault_mixed', both, 503, evaluate_alert)
            assert [item['state'] for item in alerts] == ['firing']
            detach()
            (directory / 'stop-a').touch(exist_ok=False)
            await_result(lambda: SEARCH['unavailable_port'](current), 'Candidate port still accepting', seconds=30)
            original = next(row for row in mixed_writes if row['node'] == 'current')
            replay = call('article', 'articles/create', create_body(original['key']), original['key'])
            assert replay[2] == 'rollback'
            WORKSPACE['verify_replay'](original['receipt'], verify(replay[:2]))
            load('fault_rollback', ('rollback',), 503)

            status, payload, node = call('workspace', 'getWorkspace', {'scope': scope})
            assert node == 'rollback'
            workspace = verify((status, payload))
            rename = {'scope': scope, 'name': run + '-locked', 'expectedVersion': workspace['version'],
                      'description': workspace.get('description')}
            before_lock = mysql_status()
            with ThreadPoolExecutor(max_workers=1) as blocked:
                with WORKSPACE['lock_tenant'](mysql, scope['tenantId']):
                    rename_result = blocked.submit(call, 'workspace', 'renameWorkspace', rename, run + '-lock')
                    await_result(lambda: mysql_status()['Innodb_row_lock_current_waits'] > 0,
                                 'Did not observe real MySQL row lock waits', seconds=8)
                    assert not rename_result.done()
                receipt = verify(rename_result.result()[:2])
                assert receipt['status'] == 1 and receipt['delivery'] == 0
            after_lock = mysql_status()
            evidence['controlled_lock'] = {'waits': after_lock['Innodb_row_lock_waits'] - before_lock['Innodb_row_lock_waits'],
                                           'wait_ms': after_lock['Innodb_row_lock_time'] - before_lock['Innodb_row_lock_time']}
            assert evidence['controlled_lock']['waits'] > 0
            ids = [row['receipt']['value']['articleId'] for row in all_writes]
            operations = [row['receipt']['operationId'] for row in all_writes]
            assert len(ids) == len(set(ids)) == len(operations) == len(set(operations))
            in_list = ','.join(WORKSPACE['sql_value'](article_id) for article_id in ids)
            work_condition = f"kind='PRIVATE' AND resource_id IN ({in_list})"
            remaining = mysql_sql(f"SELECT COUNT(*) FROM arte_article_search_work WHERE {work_condition} AND state <> 'DONE';")
            evidence['pending_before_recovery'] = int(remaining)
            assert evidence['pending_before_recovery'] > 0
            recovery_start = time.monotonic()
        finally:
            fault.unlink()

        await_result(lambda: indexed(run, anchor), 'Healthy indexed result did not return after fault')
        load('recovered', ('rollback',), 200)
        recovered_totals = fallback_totals()
        evidence['fallback_rejected_disabled'] = recovered_totals
        for node in both:
            assert telemetry(files[node])[-1]['admitted'] == 0
            expected = sum(window['search']['by_node'].get(node, 0) for name, window in evidence['windows'].items()
                           if name.startswith('fault'))
            assert recovered_totals[node] == expected, (node, recovered_totals, expected)
        send_alert('resolved', recovered_totals)
        assert [item['state'] for item in alerts] == ['firing', 'resolved']

        ids = [row['receipt']['value']['articleId'] for row in all_writes]
        operations = [row['receipt']['operationId'] for row in all_writes]
        in_list = ','.join(WORKSPACE['sql_value'](article_id) for article_id in ids)
        operation_list = ','.join(WORKSPACE['sql_value'](operation) for operation in operations)
        assert int(mysql_sql(f'SELECT COUNT(*) FROM arte_article_document WHERE id IN ({in_list});')) == len(ids)
        assert int(mysql_sql(f'SELECT COUNT(*) FROM arte_platform_command WHERE operation_id IN ({operation_list});')) == len(ids)

        def complete_projection():
            query = f"""SELECT COUNT(DISTINCT resource_id) FROM arte_article_search_work
                        WHERE kind='PRIVATE' AND resource_id IN ({in_list}) AND state='DONE'
                          AND source_version=applied_version AND lease_until IS NULL AND error_code IS NULL;"""
            return int(mysql_sql(query)) == len(ids)

        await_result(complete_projection, 'Not all submitted article projections reached DONE', seconds=90)
        assert indexed(original['key'], original['receipt']['value']['articleId'])
        evidence['release_to_verified_seconds'] = round(time.monotonic() - recovery_start, 3)
        evidence['durable_writes'] = len(ids)
        evidence['candidate_write_replayed'] = True
        evidence['alerts'] = alerts
        evidence['fallback_admitted'] = 0
        failures = (directory / 'es-failures').read_text().splitlines()
        evidence['injected_503'] = {kind: failures.count(kind) for kind in ('search', 'bulk')}
        assert all(evidence['injected_503'].values())
    return evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--current', type=int, required=True)
    parser.add_argument('--rollback', type=int, required=True)
    parser.add_argument('--compose-project', required=True)
    parser.add_argument('--tenant-id', required=True)
    parser.add_argument('--workspace-id', required=True)
    parser.add_argument('--control', type=Path, required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--window-seconds', type=int, default=20, choices=range(10, 61), metavar='[10-60]')
    parser.add_argument('--writes-per-second', type=int, default=WRITES_PER_SECOND)
    parser.add_argument('--searches-per-second', type=int, default=SEARCHES_PER_SECOND)
    parser.add_argument('--client-limit', type=int, default=24)
    args = parser.parse_args()
    if args.current == args.rollback or not all(0 < port <= 65535 for port in (args.current, args.rollback)):
        parser.error('需要两个不同的本地实例端口')
    if args.writes_per_second < 1 or args.searches_per_second < 2 or not 2 <= args.client_limit <= 128:
        parser.error('写入每秒至少 1 次，搜索每秒至少 2 次，在途上限须为 2 到 128')
    if not (args.control / 'es-relay.port').is_file() or any(
        (args.control / name).exists() for name in ('es-fault', 'es-failures', 'stop-a')
    ):
        parser.error('需要新建且已启动 Elasticsearch 代理的隔离信号目录')
    bearer = os.environ.get('ARTE_CAPACITY_BEARER')
    if not bearer:
        parser.error('需要在 ARTE_CAPACITY_BEARER 中提供合成工作空间所有者的登录令牌')
    scope = {'tenantId': args.tenant_id, 'workspaceId': args.workspace_id}
    result = exercise(args.current, args.rollback, scope, bearer, args.compose_project, args.control, args.window_seconds,
                      args.writes_per_second, args.searches_per_second, args.client_limit)
    args.evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('Local ingress, capacity observations and alert delivery passed', flush=True)


if __name__ == '__main__':
    main()
