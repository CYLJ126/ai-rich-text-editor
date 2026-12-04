#!/usr/bin/env bash
# Builds the standalone probe against the exact libraries inside an Arte boot JAR.
set -euo pipefail
umask 077
fixture=$(cd "$(dirname "$0")" && pwd)
jar="$(cd "$(dirname "${1:?Pass the Arte boot JAR}")" && pwd)/$(basename "$1")"
export INSPECTOR_DIR="$(cd "${INSPECTOR_DIR:?Set INSPECTOR_DIR to the built Inspector checkout}" && pwd)"
run=$(mktemp -d "${TMPDIR:-/tmp}/arte-oauth-probe.XXXXXXXX")
auth_pid=
resource_pid=
cleanup() {
    if [[ -n "$auth_pid" ]]; then kill "$auth_pid" 2>/dev/null || true; wait "$auth_pid" 2>/dev/null || true; fi
    if [[ -n "$resource_pid" ]]; then kill "$resource_pid" 2>/dev/null || true; wait "$resource_pid" 2>/dev/null || true; fi
    rm -rf "$run"
}
trap cleanup EXIT

read -r auth_port resource_port callback_port < <(python3 - <<'PY'
from contextlib import ExitStack, closing
import socket
with ExitStack() as sockets:
    listeners = [sockets.enter_context(closing(socket.socket())) for _ in range(3)]
    for listener in listeners:
        listener.bind(('127.0.0.1', 0))
    print(*(listener.getsockname()[1] for listener in listeners))
PY
)
export ARTE_PROBE_CALLBACK="http://127.0.0.1:$callback_port/oauth/callback"
export ARTE_PROBE_ORIGIN="http://127.0.0.1:$auth_port"
export ARTE_PROBE_RESOURCE="http://127.0.0.1:$resource_port/arte/mcp/article"
export ARTE_PROBE_PRIVATE_KEY="$run/private.pem"
export ARTE_PROBE_CLIENT_DIR="$run/inspector"

mkdir "$run/classes"
unzip -oq "$jar" 'BOOT-INF/lib/*.jar' -d "$run"
"${JAVA_HOME:?Use JDK 21}/bin/javac" -proc:none -cp "$run/BOOT-INF/lib/*" -d "$run/classes" "$fixture/Phase0Transport.java"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$run/private.pem" 2>/dev/null
openssl pkey -in "$run/private.pem" -pubout -outform DER -out "$run/public.der"
ARTE_PROBE_PORT="$auth_port" node "$fixture/authorization.cjs" > "$run/auth.log" 2>&1 &
auth_pid=$!
resource_origin="${ARTE_PROBE_RESOURCE%/arte/mcp/article}"
"$JAVA_HOME/bin/java" -cp "$run/classes:$run/BOOT-INF/lib/*" Phase0Transport \
    127.0.0.1 "$resource_port" "$resource_origin" "$ARTE_PROBE_ORIGIN" "$run/public.der" > "$run/resource.log" 2>&1 &
resource_pid=$!

for origin in "$ARTE_PROBE_ORIGIN" "$resource_origin"; do
    for attempt in {1..30}; do
        if curl -fsS --max-time 2 "$origin/health" >/dev/null 2>&1; then break; fi
        if [[ "$attempt" == 30 ]]; then echo 'Probe service failed to start' >&2; exit 1; fi
        sleep 1
    done
done
sed -n 's/^Ready; WebFlux MCP revisions: /WebFlux MCP revisions: /p' "$run/resource.log"
node "$fixture/inspector.cjs"
grep -m 1 '^Negotiated: 2025-11-25,' "$run/resource.log"
