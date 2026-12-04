#!/usr/bin/env bash
# Builds a standalone probe against the exact libraries inside an Arte boot JAR.
set -euo pipefail
umask 077
fixture=$(cd "$(dirname "$0")" && pwd)
jar="$(cd "$(dirname "${1:?Pass the Arte boot JAR}")" && pwd)/$(basename "$1")"
mode="${2:-http}"
if [[ "$mode" != http && "$mode" != docker-https ]]; then
    echo 'Use http or docker-https' >&2
    exit 1
fi
export INSPECTOR_DIR="$(cd "${INSPECTOR_DIR:?Set INSPECTOR_DIR to the built Inspector checkout}" && pwd)"
run=$(mktemp -d "${TMPDIR:-/tmp}/arte-oauth-probe.XXXXXXXX")
prefix="arte-oauth-$(basename "$run" | cut -d. -f2 | tr '[:upper:]' '[:lower:]')"
auth_pid=
resource_pid=
container_ids=
networks=
cleanup() {
    if [[ -n "$auth_pid" ]]; then kill "$auth_pid" 2>/dev/null || true; wait "$auth_pid" 2>/dev/null || true; fi
    if [[ -n "$resource_pid" ]]; then kill "$resource_pid" 2>/dev/null || true; wait "$resource_pid" 2>/dev/null || true; fi
    for id in $container_ids; do docker rm -f "$id" >/dev/null 2>&1 || true; done
    for network in $networks; do docker network rm "$network" >/dev/null 2>&1 || true; done
    rm -rf "$run"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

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
export ARTE_PROBE_PRIVATE_KEY="$run/private.pem"
export ARTE_PROBE_CLIENT_DIR="$run/inspector"
mkdir "$run/classes"
unzip -oq "$jar" 'BOOT-INF/lib/*.jar' -d "$run"
"${JAVA_HOME:?Use JDK 21}/bin/javac" -proc:none -cp "$run/BOOT-INF/lib/*" -d "$run/classes" "$fixture/Phase0Transport.java"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$run/private.pem" 2>/dev/null
openssl pkey -in "$run/private.pem" -pubout -outform DER -out "$run/public.der"

start_container() {
    local id
    id=$(docker run --rm -d --pull=never --label "arte.oauth.probe=$prefix" "$@")
    container_ids="$container_ids $id"
}

start_https() {
    export ARTE_PROBE_ORIGIN="https://127.0.0.1:$resource_port"
    export ARTE_PROBE_RESOURCE="$ARTE_PROBE_ORIGIN/arte/mcp/article"
    export NODE_EXTRA_CA_CERTS="$run/tls/tls.crt"
    export CURL_CA_BUNDLE="$NODE_EXTRA_CA_CERTS"
    mkdir "$run/tls" "$run/nginx"
    cp "$fixture/nginx.conf" "$run/nginx/probe.conf"
    openssl req -x509 -days 1 -newkey rsa:2048 -nodes -subj '/CN=127.0.0.1' \
        -addext subjectAltName=IP:127.0.0.1 -keyout "$run/tls/tls.key" -out "$NODE_EXTRA_CA_CERTS" 2>/dev/null
    ARTE_PROBE_CERT_SPKI=$(openssl x509 -in "$NODE_EXTRA_CA_CERTS" -pubkey -noout |
        openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary | openssl base64 -A)
    export ARTE_PROBE_CERT_SPKI

    docker network create --internal "$prefix" >/dev/null
    networks="$prefix"
    docker network create "$prefix-edge" >/dev/null
    networks="$networks $prefix-edge"
    start_container --name "$prefix-auth" --network "$prefix" --network-alias authorization \
        -e ARTE_PROBE_ORIGIN -e ARTE_PROBE_RESOURCE -e ARTE_PROBE_CALLBACK \
        -e ARTE_PROBE_PRIVATE_KEY=/probe/private.pem -e ARTE_PROBE_PORT=8080 -e ARTE_PROBE_BIND=0.0.0.0 \
        --mount "type=bind,src=$run/private.pem,dst=/probe/private.pem,readonly" \
        --mount "type=bind,src=$fixture/authorization.cjs,dst=/probe/authorization.cjs,readonly" \
        node:22-alpine node /probe/authorization.cjs
    for node in a b; do
        start_container --name "$prefix-resource-$node" --network "$prefix" --network-alias "resource-$node" \
            --mount "type=bind,src=$run/classes,dst=/probe/classes,readonly" \
            --mount "type=bind,src=$run/BOOT-INF/lib,dst=/probe/lib,readonly" \
            --mount "type=bind,src=$run/public.der,dst=/probe/public.der,readonly" \
            eclipse-temurin:21-jre-noble java -cp '/probe/classes:/probe/lib/*' Phase0Transport \
            0.0.0.0 8080 "$ARTE_PROBE_ORIGIN" "$ARTE_PROBE_ORIGIN" /probe/public.der
    done
    start_container --name "$prefix-nginx" --network "$prefix-edge" --publish "127.0.0.1:$resource_port:8443" \
        --mount "type=bind,src=$run/tls,dst=/tls,readonly" \
        --mount "type=bind,src=$run/nginx,dst=/probe-nginx,readonly" \
        nginx:1.27-alpine nginx -c /probe-nginx/probe.conf -g 'daemon off;'
    docker network connect "$prefix" "$prefix-nginx"
}

wait_for() {
    local url="$1"
    for attempt in {1..30}; do
        if curl -fsS --max-time 2 "$url" >/dev/null 2>&1; then return 0; fi
        sleep 1
    done
    echo "Probe service did not become ready in $mode mode" >&2
    if [[ "$mode" == docker-https ]]; then
        docker logs "$prefix-nginx" >&2 || true
        docker logs "$prefix-resource-a" >&2 || true
        docker logs "$prefix-auth" >&2 || true
    fi
    return 1
}

if [[ "$mode" == http ]]; then
    export ARTE_PROBE_ORIGIN="http://127.0.0.1:$auth_port"
    export ARTE_PROBE_RESOURCE="http://127.0.0.1:$resource_port/arte/mcp/article"
    resource_origin="${ARTE_PROBE_RESOURCE%/arte/mcp/article}"
    ARTE_PROBE_PORT="$auth_port" node "$fixture/authorization.cjs" > "$run/auth.log" 2>&1 &
    auth_pid=$!
    "$JAVA_HOME/bin/java" -cp "$run/classes:$run/BOOT-INF/lib/*" Phase0Transport \
        127.0.0.1 "$resource_port" "$resource_origin" "$ARTE_PROBE_ORIGIN" "$run/public.der" > "$run/resource.log" 2>&1 &
    resource_pid=$!
    wait_for "$ARTE_PROBE_ORIGIN/health"
    wait_for "$resource_origin/health"
else
    start_https
    wait_for "$ARTE_PROBE_ORIGIN/.well-known/oauth-authorization-server"
    wait_for "$ARTE_PROBE_ORIGIN/health"
    node "$fixture/https-checks.cjs"
fi

node "$fixture/contract-checks.cjs"
node "$fixture/inspector.cjs"
if [[ "$mode" == docker-https ]]; then
    docker logs "$prefix-resource-a" > "$run/resource.log" 2>&1
    cat > "$run/nginx/probe.conf" <<'NGINX'
events {}
http {
    access_log off;
    server {
        listen 8443 ssl;
        ssl_certificate /tls/tls.crt;
        ssl_certificate_key /tls/tls.key;
        location / { return 404; }
    }
}
NGINX
    docker exec "$prefix-nginx" nginx -c /probe-nginx/probe.conf -s reload >/dev/null 2>&1
    for attempt in {1..10}; do
        closed=$(curl -sS -o /dev/null -w '%{http_code}' --max-time 3 "$ARTE_PROBE_RESOURCE")
        if [[ "$closed" == 404 ]]; then break; fi
        if [[ "$attempt" == 10 ]]; then echo 'Disabled OAuth route did not close' >&2; exit 1; fi
        sleep 1
    done
    node "$fixture/https-checks.cjs" closed
fi
sed -n 's/^Ready; WebFlux MCP revisions: /WebFlux MCP revisions: /p' "$run/resource.log"
grep -m 1 '^Negotiated: 2025-11-25,' "$run/resource.log"
