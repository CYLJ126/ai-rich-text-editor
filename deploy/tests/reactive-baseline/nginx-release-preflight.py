#!/usr/bin/env python3
"""在现有 Nginx 的专用回环监听器上复验容量和摘流。"""

import argparse
from contextlib import contextmanager
from functools import partial
from hashlib import sha256
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
from threading import Thread
import time


SCRIPTS = Path(__file__).resolve().parent
CAPACITY = runpy.run_path(str(SCRIPTS / 'ingress-capacity.py'))
NGINX = 'nginx-gateway'
CONFIG = Path('/usr/local/workspace/docker/nginx/conf.d')


def run(*command):
    return subprocess.check_output(command, text=True, timeout=25, stderr=subprocess.STDOUT)


def reload_nginx():
    run('docker', 'exec', NGINX, 'nginx', '-t')
    run('docker', 'exec', NGINX, 'nginx', '-s', 'reload')


def active_configs(exclude):
    return {p.name: sha256(p.read_bytes()).hexdigest() for p in CONFIG.glob('*.conf') if p != exclude}


@contextmanager
def nginx_ingress(current, rollback, *, project, entry, directory, proof):
    identifier = project.rsplit('-', 1)[-1]
    config = CONFIG / f'arte-s13-preflight-{identifier}.conf'
    pending = config.with_suffix('.tmp')
    assert not config.exists() and not pending.exists(), 'Nginx fixture already exists'
    original = active_configs(config)
    alerts = []

    class Alerts(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            size = int(self.headers.get('Content-Length', 0))
            if self.path != CAPACITY['ALERT_PATH'] or not 0 < size <= 2048:
                self.send_error(400)
                return
            message = json.loads(self.rfile.read(size))
            if message.get('state') not in ('firing', 'resolved'):
                self.send_error(400)
                return
            alerts.append(message)
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', '2')
            self.end_headers()
            self.wfile.write(b'{}')

    with ThreadingHTTPServer(('127.0.0.1', 0), Alerts) as receiver:
        receiver_thread = Thread(target=receiver.serve_forever, daemon=True)
        receiver_thread.start()

        def apply(mode):
            candidate = f'server 127.0.0.1:{current};' if mode == 'mixed' else ''
            upstream = f'arte_s13_{identifier}'
            route = f'arte_s13_backend_{identifier}'
            style = f'arte_s13_log_{identifier}'
            pending.write_text(f'''
upstream {upstream} {{
  zone {upstream} 64k;
  {candidate}
  server 127.0.0.1:{rollback};
}}
map $upstream_addr ${route} {{
  default "";
  "127.0.0.1:{current}" current;
  "127.0.0.1:{rollback}" rollback;
}}
log_format {style} 'ARTE_PREFLIGHT_{identifier} $msec $request_time $upstream_response_time $status $uri';
server {{
  listen 127.0.0.1:{entry};
  server_name _;
  access_log /dev/stdout {style};
  location /arte/ {{
    proxy_http_version 1.1;
    proxy_next_upstream off;
    proxy_set_header Connection "";
    proxy_pass http://{upstream};
    add_header X-Fixture-Node ${route} always;
    add_header X-Fixture-Ingress-Mode {mode} always;
  }}
  location = {CAPACITY['ALERT_PATH']} {{ proxy_pass http://127.0.0.1:{receiver.server_port}; }}
}}
''', encoding='utf-8')
            pending.chmod(0o644)
            pending.replace(config)
            started = time.monotonic()
            reload_nginx()
            deadline = started + 12
            while time.monotonic() < deadline:
                connection = HTTPConnection('127.0.0.1', entry, timeout=2)
                try:
                    connection.request('POST', '/arte/auth/getPubKey', '{}', {'Content-Type': 'application/json'})
                    with connection.getresponse() as response:
                        response.read()
                        if response.status == 200 and response.getheader('X-Fixture-Ingress-Mode') == mode:
                            proof[f'{mode}_ready_seconds'] = round(time.monotonic() - started, 3)
                            return
                except OSError:
                    pass
                finally:
                    connection.close()
                time.sleep(0.1)
            raise AssertionError(f'Nginx listener did not become ready in {mode} mode')

        try:
            apply('mixed')
            yield entry, partial(apply, 'detached'), alerts
        finally:
            pending.unlink(missing_ok=True)
            if config.exists():
                config.unlink()
                reload_nginx()
            proof['existing_nginx_configs_verified'] = active_configs(config) == original
            receiver.shutdown()
            receiver_thread.join()
            (directory / 'nginx-ingress.json').write_text(json.dumps(proof, indent=2) + '\n', encoding='utf-8')
            assert proof['existing_nginx_configs_verified'], 'Unrelated Nginx configuration changed during rehearsal'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--control', type=Path, required=True)
    args = parser.parse_args()
    directory = args.control.resolve()
    if not re.fullmatch(r'/usr/local/workspace/macTest/arte-s13\.[A-Za-z0-9]{8}', str(directory)):
        parser.error('需要 macTest 下本轮专用工作目录')
    project = (directory / 'project').read_text().strip()
    assert re.fullmatch(r'arte-s13-remote-[0-9]{14}', project)
    assert not any((directory / marker).exists() for marker in ('es-fault', 'es-failures', 'stop-a'))
    current, rollback, entry = (int((directory / path).read_text())
                                for path in ('nodes/new.port', 'nodes/old.port', 'nginx.port'))
    assert len({current, rollback, entry}) == 3 and all(1024 < p < 65536 for p in (current, rollback, entry))
    bearer = os.environ['ARTE_CAPACITY_BEARER']
    scope = {'tenantId': os.environ['ARTE_CAPACITY_TENANT'], 'workspaceId': os.environ['ARTE_CAPACITY_WORKSPACE']}
    proof = {}
    factory = partial(nginx_ingress, project=project, entry=entry, directory=directory, proof=proof)
    result = CAPACITY['exercise'](current, rollback, scope, bearer, project, directory, 15,
                                  client_limit=64, ingress_factory=factory, ramp_rates=((1, 2), (2, 4)))
    (directory / 'nginx-capacity.json').write_text(json.dumps({**result, 'nginx': proof}, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    main()
