#!/usr/bin/env bash
# Fresh MySQL and loopback-only HTTPS checks for OAuth and its MCP resources.
set -euo pipefail
umask 077
fixture_dir=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$fixture_dir/../../../../../.." && pwd)
arte_jar="$(cd "$(dirname "${1:?Pass the site boot JAR}")" && pwd)/$(basename "$1")"
auth_jar="$(cd "$(dirname "${2:?Pass the authorization boot JAR}")" && pwd)/$(basename "$2")"
site_image="${3:?Pass a local ARTE backend image with its entrypoint}"
mode="${4:-1a}"
if [[ "$mode" != 1a && "$mode" != 1b && "$mode" != 2 && "$mode" != 3 && "$mode" != joint ]]; then
    echo 'Use 1a, 1b, 2, 3 or joint' >&2
    exit 1
fi
catalog=false
if [[ "$mode" == 2 || "$mode" == 3 || "$mode" == joint ]]; then catalog=true; fi
tools_enabled=false
if [[ "$mode" == 3 ]]; then tools_enabled=true; fi
export INSPECTOR_DIR="$(cd "${INSPECTOR_DIR:?Set INSPECTOR_DIR to the built Inspector checkout}" && pwd)"
test -x "${JAVA_HOME:?Set JAVA_HOME to JDK 21}/bin/javac"
if [[ ! -f "$arte_jar" || ! -f "$auth_jar" ]]; then
    echo 'Both boot JARs are required' >&2
    exit 1
fi
fixture="$root/backend/arte-app/src/test/fixtures/oauth-phase0"
r=$(mktemp -d "${TMPDIR:-/tmp}/arte-oauth-1a.XXXXXXXX")
prefix=arte-oauth-1a-$(basename "$r" | awk -F. '{print tolower($NF)}')
label="arte.oauth1a=$prefix"
cleanup() {
    local id
    while IFS= read -r id; do
        if [[ -n "$id" ]]; then docker rm -f -v "$id" >/dev/null 2>&1 || true; fi
    done < <(docker ps -aq --filter "label=$label")
    for network in "$prefix" "$prefix-edge"; do
        docker network rm "$network" >/dev/null 2>&1 || true
    done
    docker volume rm "$prefix-secrets" >/dev/null 2>&1 || true
    rm -rf "$r"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

export MYSQL_ROOT_PASSWORD="$(openssl rand -hex 24)"
export MYSQL_PASSWORD="$(openssl rand -hex 24)"
export MYSQL_DATABASE=arte_acceptance MYSQL_USER=arte_test
openssl rand -hex 16 > "$r/initial.password"
openssl rand -hex 24 > "$r/auth.password"
docker network create --internal --label "$label" "$prefix" >/dev/null
docker network create --label "$label" "$prefix-edge" >/dev/null
docker run -d --pull=never --label "$label" --name "$prefix-db" --network "$prefix" --network-alias mysql \
  -e MYSQL_ROOT_PASSWORD -e MYSQL_DATABASE -e MYSQL_USER -e MYSQL_PASSWORD \
  --mount "type=bind,src=$root/deploy/mysql/sql/arte-current-schema.sql,dst=/docker-entrypoint-initdb.d/01-arte.sql,readonly" \
  --mount "type=bind,src=$root/backend/arte-auth/scripts/arte-oauth-ddl-mysql.sql,dst=/docker-entrypoint-initdb.d/02-oauth.sql,readonly" \
  --mount "type=bind,src=$root/backend/arte-auth/scripts/arte-oauth-catalog-ddl-mysql.sql,dst=/docker-entrypoint-initdb.d/03-catalog.sql,readonly" \
  --mount "type=bind,src=$root/backend/arte-auth/scripts/catalog-subject-admin.sh,dst=/arte-catalog-subject-admin.sh,readonly" \
  --mount "type=bind,src=$root/backend/arte-app/scripts,dst=/arte-schema/app,readonly" \
  --mount "type=bind,src=$root/backend/arte-ai/scripts,dst=/arte-schema/ai,readonly" \
  --mount "type=bind,src=$root/backend/arte-article/scripts,dst=/arte-schema/article,readonly" \
  mysql:8.4 --innodb-buffer-pool-size=96M --performance-schema=OFF --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci >/dev/null
docker run -d --pull=never --label "$label" --name "$prefix-redis" --network "$prefix" --network-alias redis redis:7.4-alpine redis-server --save '' --appendonly no >/dev/null
for attempt in {1..70}; do
  if docker exec "$prefix-db" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -h127.0.0.1 -u"$MYSQL_USER" "$MYSQL_DATABASE" -Nse "SELECT COUNT(*) FROM arte_oauth_catalog_subject"' >/dev/null 2>&1; then break; fi
  if [[ "$attempt" == 70 ]]; then echo "MySQL initialization failed"; exit 1; fi
  sleep 1
done
docker exec -i "$prefix-db" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot "$MYSQL_DATABASE"' <<SQL
CREATE USER 'arte_auth'@'%' IDENTIFIED BY '$(cat "$r/auth.password")';
GRANT SELECT (id, user_name, create_time, status, security_epoch, password) ON arte_acceptance.arte_rbac_user TO 'arte_auth'@'%';
GRANT SELECT (subject_id, provider, external_user_id, external_created_at, retired_at) ON arte_acceptance.arte_platform_principal_identity TO 'arte_auth'@'%';
GRANT SELECT (id, state) ON arte_acceptance.arte_platform_tenant TO 'arte_auth'@'%';
GRANT SELECT (tenant_id, id, name, state) ON arte_acceptance.arte_platform_workspace TO 'arte_auth'@'%';
GRANT SELECT (tenant_id, subject_id, state, generation) ON arte_acceptance.arte_platform_tenant_member TO 'arte_auth'@'%';
GRANT SELECT (tenant_id, workspace_id, subject_id, state, generation) ON arte_acceptance.arte_platform_workspace_member TO 'arte_auth'@'%';
GRANT SELECT, INSERT, UPDATE ON arte_acceptance.oauth2_registered_client TO 'arte_auth'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON arte_acceptance.oauth2_authorization TO 'arte_auth'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON arte_acceptance.oauth2_authorization_consent TO 'arte_auth'@'%';
GRANT SELECT, INSERT ON arte_acceptance.arte_oauth_client_state TO 'arte_auth'@'%';
GRANT SELECT, INSERT, UPDATE ON arte_acceptance.arte_oauth_grant TO 'arte_auth'@'%';
GRANT SELECT, INSERT ON arte_acceptance.arte_oauth_catalog_subject TO 'arte_auth'@'%';
SQL
printf '%s\n' 'MySQL ready with table and column permissions'

read -r port callback_port app_port < <(python3 - <<'PY'
import socket
listeners = [socket.socket() for _ in range(3)]
for listener in listeners:
    listener.bind(('127.0.0.1', 0))
print(*(listener.getsockname()[1] for listener in listeners))
PY
)
origin="https://127.0.0.1:$port"
callback="http://127.0.0.1:$callback_port/oauth/callback"
mkdir -p "$r/tls" "$r/probe/classes" "$r/nginx"
openssl req -x509 -days 1 -newkey rsa:2048 -nodes -subj '/CN=127.0.0.1' \
  -addext subjectAltName=IP:127.0.0.1,DNS:oauth-proxy -keyout "$r/tls/tls.key" -out "$r/tls/tls.crt" 2>/dev/null
openssl x509 -in "$r/tls/tls.crt" -pubkey -noout | openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary | openssl base64 -A > "$r/tls/spki"
node - "$r" <<'NODE'
const {generateKeyPairSync, randomUUID}=require('node:crypto');
const {writeFileSync}=require('node:fs');
const path=process.argv[2];
const {privateKey,publicKey}=generateKeyPairSync('rsa',{modulusLength:2048});
const jwk={...privateKey.export({format:'jwk'}),kid:randomUUID(),alg:'RS256',use:'sig'};
writeFileSync(path+'/signing.jwk',JSON.stringify({keys:[jwk]}),{mode:0o600});
writeFileSync(path+'/probe/public.der',publicKey.export({format:'der',type:'spki'}),{mode:0o600});
NODE
if [[ "$mode" == 1a ]]; then
    unzip -oq "$arte_jar" 'BOOT-INF/lib/*.jar' -d "$r/probe"
    "$JAVA_HOME/bin/javac" -proc:none -cp "$r/probe/BOOT-INF/lib/*" -d "$r/probe/classes" "$fixture/Phase0Transport.java"
fi
cat > "$r/auth.env" <<ENV
ARTE_AUTH_BIND=0.0.0.0
ARTE_AUTH_ISSUER=$origin
ARTE_AUTH_CALLBACK=$callback
ARTE_AUTH_SIGNING_JWK=/run/oauth/signing.jwk
ARTE_AUTH_TOOLS_ENABLED=$tools_enabled
ARTE_AUTH_DB_URL=jdbc:mysql://mysql:3306/arte_acceptance?sslMode=REQUIRED&preserveInstants=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true
ARTE_AUTH_DB_USER=arte_auth
ARTE_AUTH_DB_PASSWORD=$(cat "$r/auth.password")
ENV
cat > "$r/app.env" <<ENV
TZ=Asia/Shanghai
JAVA_OPTS=-Xms256m -Xmx768m
SERVER_PORT=12636
SPRING_WEBFLUX_BASE_PATH=/arte
SPRING_APPLICATION_NAME=ArteOAuthAccountFixture
LOGGING_CONFIG=classpath:log4j2.xml
ARTE_LOG_PATH=/tmp/arte-logs
ARTE_DB_R2DBC_URL=r2dbc:mysql://mysql:3306/arte_acceptance?sslMode=DISABLED&connectionTimeZone=Asia/Shanghai&forceConnectionTimeZoneToSession=true
ARTE_DB_USERNAME=arte_test
ARTE_DB_PASSWORD=$MYSQL_PASSWORD
ARTE_DB_R2DBC_MAX_SIZE=8
REDIS_ADDRESS=redis://redis:6379
JWT_ONLINE_KEY=$prefix:
JWT_DEFAULT_PASSWORD=$(cat "$r/initial.password")
ARTE_PLATFORM_OUTBOX_ENABLED=true
ARTE_ARTICLE_WRITING_ENABLED=true
ARTE_ARTICLE_MCP_ENABLED=true
ARTE_ARTICLE_SEARCH_ELASTICSEARCH_ENABLED=false
ARTE_ARTICLE_SEARCH_SEMANTIC_ENABLED=false
ARTE_AI_ENABLED=false
ARTE_HOMEPAGE_WEBSITE_LOADWHENSTART=false
ELASTICSEARCH_URIS=http://127.0.0.1:9
HTTP_PROXY_HOST=
HTTP_PROXY_PORT=0
ENV
start_auth() {
    docker run -d --pull=never --label "$label" --name "$prefix-auth" --network "$prefix" --network-alias auth --env-file "$r/auth.env" \
      --mount "type=bind,src=$r/signing.jwk,dst=/run/oauth/signing.jwk,readonly" --mount "type=bind,src=$auth_jar,dst=/run/oauth/app.jar,readonly" \
      "$@" eclipse-temurin:21-jre-noble java -Xms64m -Xmx384m -XX:ActiveProcessorCount=2 -jar /run/oauth/app.jar >/dev/null
}
start_auth
docker volume create --label "$label" "$prefix-secrets" >/dev/null
metadata_path=/.well-known/oauth-protected-resource/arte/mcp/article
if [[ "$mode" == 1a ]]; then
    docker run -d --pull=never --label "$label" --name "$prefix-resource" --network "$prefix" --network-alias resource \
      --mount "type=bind,src=$r/probe,dst=/probe,readonly" eclipse-temurin:21-jre-noble \
      java -cp '/probe/classes:/probe/BOOT-INF/lib/*' Phase0Transport 0.0.0.0 8080 "$origin" "$origin" /probe/public.der >/dev/null
    docker run -d --pull=never --label "$label" --name "$prefix-app" --network "$prefix" --network-alias arte-app --env-file "$r/app.env" \
      --mount "type=bind,src=$arte_jar,dst=/app/arte-app-boot.jar,readonly" --mount "type=volume,src=$prefix-secrets,dst=/app/secrets" \
      "$site_image" >/dev/null
    resource_a=resource:8080
    resource_b=$resource_a
    metadata_upstream=$metadata_path
else
    "$JAVA_HOME/bin/keytool" -importcert -noprompt -alias fixture -file "$r/tls/tls.crt" \
      -keystore "$r/tls/trust.p12" -storetype PKCS12 -storepass changeit >/dev/null 2>&1
    cursor_key=$(openssl rand -base64 32 | tr '+/' '-_')
    oauth_json=$(node -p 'JSON.stringify({arte:{article:{mcp:{oauth:{enabled:true,"catalog-enabled":process.argv[3]==="true","tools-enabled":process.argv[4]==="true",issuer:process.argv[1],"jwk-set-uri":"https://oauth-proxy:8443/oauth2/jwks"}},search:{"cursor-key":process.argv[2]}}}})' "$origin" "$cursor_key" "$catalog" "$tools_enabled")
    fixture_tool_env=()
    if [[ "$tools_enabled" == true ]]; then
        : "${ARTE_AI_EXECUTION_SCHEDULING_TOOL_MANIFEST:?Set the manifest with ToolManifestCalculatorTest}"
        if [[ ! "$ARTE_AI_EXECUTION_SCHEDULING_TOOL_MANIFEST" =~ ^[0-9a-f]{64}$ ]]; then
            echo 'Expected the approved tool manifest SHA-256' >&2
            exit 1
        fi
        fixture_tool_env=(-e ARTE_AI_EXECUTION_SCHEDULING_TOOL_MANIFEST)
    fi
    for instance in arte-app arte-peer; do
        docker run -d --pull=never --label "$label" --name "$prefix-$instance" --network "$prefix" --network-alias "$instance" \
          --env-file "$r/app.env" -e ARTE_AI_ENABLED=true -e ARTE_AI_LOCAL_EMBEDDING_PROVIDER=none \
          ${fixture_tool_env[@]+"${fixture_tool_env[@]}"} \
          -e "ARTE_MODEL_CREDENTIAL_KEY=$(openssl rand -base64 16)" -e "SPRING_APPLICATION_JSON=$oauth_json" \
          -e 'JAVA_OPTS=-Xms128m -Xmx512m -XX:ActiveProcessorCount=2 -Djavax.net.ssl.trustStore=/oauth/trust.p12 -Djavax.net.ssl.trustStorePassword=changeit' \
          --mount "type=bind,src=$r/tls/trust.p12,dst=/oauth/trust.p12,readonly" \
          --mount "type=bind,src=$arte_jar,dst=/app/arte-app-boot.jar,readonly" --mount "type=volume,src=$prefix-secrets,dst=/app/secrets" \
          "$site_image" >/dev/null
        if [[ "$instance" == arte-app ]]; then
            for attempt in {1..25}; do
                if docker exec "$prefix-arte-app" test -s /app/config/security.env 2>/dev/null; then break; fi
                sleep 1
            done
        fi
    done
    resource_a=arte-app:12636
    resource_b=arte-peer:12636
    metadata_upstream=/arte$metadata_path
fi
cat > "$r/nginx/probe.conf" <<NGINX
events {}
http {
    access_log off;
    error_log /dev/stderr crit;
    resolver 127.0.0.11 ipv6=off;
    map \$http_x_arte_probe_target \$resource {
        default $resource_a;
        b $resource_b;
    }
    server {
        listen 8443 ssl;
        ssl_certificate /tls/tls.crt;
        ssl_certificate_key /tls/tls.key;
        set \$auth auth:12637;
        proxy_set_header Forwarded "";
        proxy_set_header X-Forwarded-Prefix "";
        proxy_set_header Host 127.0.0.1:$port;
        proxy_set_header X-Forwarded-Host 127.0.0.1:$port;
        proxy_set_header X-Forwarded-Proto https;
        proxy_set_header X-Forwarded-Port $port;
        proxy_set_header X-Forwarded-For \$remote_addr;
        location ~ ^/(oauth2/(authorize|token|jwks|login|consent|logout|grants|grants/revoke)|\.well-known/oauth-authorization-server)\$ {
            proxy_pass http://\$auth;
        }
        location = /arte/mcp/article { proxy_pass http://\$resource; proxy_buffering off; }
        location ^~ /arte/mcp/article/ { proxy_pass http://\$resource; }
        location = /arte/mcp/article-catalog { proxy_pass http://\$resource; proxy_buffering off; }
        location = /arte/mcp/tools { proxy_pass http://\$resource; proxy_buffering off; }
        location ^~ /arte/mcp/tools/ { proxy_pass http://\$resource; }
        location = /.well-known/oauth-protected-resource/arte/mcp/tools {
            proxy_pass http://\$resource/arte/.well-known/oauth-protected-resource/arte/mcp/tools;
        }
        location = /.well-known/oauth-protected-resource/arte/mcp/article-catalog {
            proxy_pass http://\$resource/arte/.well-known/oauth-protected-resource/arte/mcp/article-catalog;
        }
        location = /arte/mcp { proxy_pass http://\$resource; proxy_buffering off; }
        location = $metadata_path { proxy_pass http://\$resource$metadata_upstream; }
        location / { return 404; }
    }
    server {
        listen 8080;
        location ~ ^/node-a(/arte/.*)\$ {
            set \$app arte-app:12636;
            proxy_pass http://\$app\$1\$is_args\$args;
        }
        location / { return 404; }
    }
}
NGINX
docker run -d --pull=never --label "$label" --name "$prefix-proxy" --network "$prefix-edge" \
  --publish "127.0.0.1:$port:8443" --publish "127.0.0.1:$app_port:8080" \
  --mount "type=bind,src=$r/tls,dst=/tls,readonly" --mount "type=bind,src=$r/nginx,dst=/probe-nginx,readonly" \
  nginx:1.27-alpine nginx -c /probe-nginx/probe.conf -g 'daemon off;' >/dev/null
docker network connect --alias oauth-proxy "$prefix" "$prefix-proxy"

export ARTE_PROBE_ORIGIN="$origin" ARTE_PROBE_CALLBACK="$callback" ARTE_PROBE_RESOURCE="$origin/arte/mcp/article"
export ARTE_PROBE_CERT_SPKI="$(cat "$r/tls/spki")" NODE_EXTRA_CA_CERTS="$r/tls/tls.crt"
export ARTE_PROBE_CLIENT_DIR="$r/inspector" ARTE_PROBE_CLIENT_ID=arte-inspector ARTE_PROBE_ARTE_LOGIN="$r/login.json"
export ARTE_TEST_DB="$prefix-db" ARTE_TEST_STATION_URL="http://127.0.0.1:$app_port/node-a/arte"
export ARTE_TEST_ACCOUNT_PASSWORD_FILE="$r/initial.password"
for attempt in {1..60}; do
    if curl -fsS --max-time 2 --cacert "$NODE_EXTRA_CA_CERTS" "$origin/.well-known/oauth-authorization-server" >/dev/null 2>&1 \
        && curl -fsS --max-time 2 --cacert "$NODE_EXTRA_CA_CERTS" "$origin$metadata_path" >/dev/null 2>&1 \
        && curl -fsS --max-time 2 --cacert "$NODE_EXTRA_CA_CERTS" -H 'X-Arte-Probe-Target: b' "$origin$metadata_path" >/dev/null 2>&1 \
        && curl -fsS --max-time 2 -X POST "$ARTE_TEST_STATION_URL/auth/getPubKey" >/dev/null 2>&1; then
        break
    fi
    if [[ "$attempt" == 60 ]]; then echo 'Isolated authorization, resource or site app did not become ready' >&2; exit 1; fi
    sleep 1
done
if [[ "$tools_enabled" == true ]]; then
    for instance in arte-app arte-peer; do
        for attempt in {1..20}; do
            worker_log=$(docker logs "$prefix-$instance" 2>&1 | awk '/AI tool dispatch readiness/ { line=$0 } END { print line }')
            if [[ "$worker_log" == *"ready=true"* ]]; then break; fi
            if [[ "$attempt" == 20 ]]; then
                echo "Tool Worker $instance is not ready. Compute the fixture manifest with AI and article writing enabled." >&2
                exit 1
            fi
            sleep 1
        done
    done
fi
node "$fixture_dir/site-account.cjs"
if [[ "$catalog" == true ]]; then
    export ARTE_TEST_CATALOG_LOGIN="$r/catalog-login.json"
    ARTE_PROBE_ARTE_LOGIN="$ARTE_TEST_CATALOG_LOGIN" node "$fixture_dir/site-account.cjs"
    export ARTE_CATALOG_ISSUER="$origin" ARTE_CATALOG_CLIENT_SECRET_FILE="$r/catalog.secret"
    export ARTE_CATALOG_TENANT_ID=$(node -p 'JSON.parse(require("fs").readFileSync(process.argv[1])).tenant' "$ARTE_TEST_CATALOG_LOGIN")
    export ARTE_CATALOG_WORKSPACE_ID=$(node -p 'JSON.parse(require("fs").readFileSync(process.argv[1])).workspace' "$ARTE_TEST_CATALOG_LOGIN")
    openssl rand -hex 24 > "$ARTE_CATALOG_CLIENT_SECRET_FILE"
    cat > "$r/catalog.env" <<ENV
ARTE_AUTH_CATALOG_ENABLED=true
ARTE_AUTH_CATALOG_TENANT_ID=$ARTE_CATALOG_TENANT_ID
ARTE_AUTH_CATALOG_WORKSPACE_ID=$ARTE_CATALOG_WORKSPACE_ID
ARTE_AUTH_CATALOG_SECRET_FILE=/run/oauth/catalog.secret
ENV
    docker rm -f "$prefix-auth" >/dev/null
    start_auth --env-file "$r/catalog.env" \
      --mount "type=bind,src=$ARTE_CATALOG_CLIENT_SECRET_FILE,dst=/run/oauth/catalog.secret,readonly"
    docker exec "$prefix-db" sh -c 'umask 077; printf "[client]\nuser=root\npassword=%s\n" "$MYSQL_ROOT_PASSWORD" > /tmp/catalog-operator.cnf'
    for attempt in {1..35}; do
        if curl -fsS --max-time 2 --cacert "$NODE_EXTRA_CA_CERTS" "$origin/.well-known/oauth-authorization-server" 2>/dev/null | awk '
            /client_credentials/ {ready=1} END {exit !ready}' \
            && docker exec "$prefix-db" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot "$MYSQL_DATABASE" -Nse "SELECT subject_id FROM arte_oauth_catalog_subject"' | awk 'NF {row=1} END {exit !row}'; then
            break
        fi
        if [[ "$attempt" == 35 ]]; then echo 'Catalog authorization did not become ready' >&2; exit 1; fi
        sleep 1
    done
fi
if [[ "$mode" == 1a ]]; then
    node "$fixture/inspector.cjs"
    node "$fixture_dir/transactions.cjs"
elif [[ "$mode" == 1b || "$mode" == joint ]]; then
    export ARTE_TEST_SIGNING_JWK="$r/signing.jwk"
    if ! node "$fixture_dir/article-resource.cjs"; then
        for instance in arte-app arte-peer; do
            docker logs "$prefix-$instance" 2>&1 | awk '/Article OAuth MCP tool=|returned invalid structuredContent|returned no structuredContent/' | tail -12 >&2 || true
        done
        exit 1
    fi
fi
if [[ "$tools_enabled" == true ]]; then
    export ARTE_TEST_SIGNING_JWK="$r/signing.jwk"
    if ! node "$fixture_dir/tool-resource.cjs"; then
        docker exec "$prefix-db" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot "$MYSQL_DATABASE" -Nse "SELECT next_attempt, JSON_UNQUOTE(JSON_EXTRACT(workspace_snapshot, '\''$.body.state'\'')), JSON_UNQUOTE(JSON_EXTRACT(workspace_snapshot, '\''$.body.error.code'\'')) FROM arte_ai_invocation; SELECT work_class, token, queue_pending, finished, delivered FROM arte_ai_outbox WHERE kind='\''DISPATCH'\''"' >&2 || true
        for instance in arte-app arte-peer; do
            docker logs "$prefix-$instance" 2>&1 | awk '/AI_TOOL_DISCOVERY|OAuth MCP tool=|AI dispatch|AI classified dispatch|AI tool dispatch readiness/' | tail -18 >&2 || true
        done
        exit 1
    fi
elif [[ "$catalog" == true ]]; then
    export ARTE_TEST_SIGNING_JWK="$r/signing.jwk" ARTE_TEST_CATALOG_MODE="$mode"
    node "$fixture_dir/catalog-resource.cjs"
fi
