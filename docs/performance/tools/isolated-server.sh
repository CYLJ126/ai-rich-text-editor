#!/bin/sh
set -eu
network=arte-performance-p01
mysql_container=${ARTE_PERF_MYSQL_CONTAINER:-mysql}
redis_container=arte-performance-redis
backend_container=arte-performance-backend
delay_container=arte-performance-mysql-delay
repo=$(git rev-parse --show-toplevel)
private="$repo/docs/performance/.local"
jar="${ARTE_PERF_JAR:-$repo/backend/arte-app/target/arte-app-boot.jar}"

case "${1:-}" in
  stop)
    docker stop -t 15 "$backend_container" >/dev/null 2>&1 || true
    docker rm -f "$backend_container" "$redis_container" "$delay_container" >/dev/null 2>&1 || true
    docker network disconnect "$network" "$mysql_container" >/dev/null 2>&1 || true
    docker network rm "$network" >/dev/null 2>&1 || true
    exit 0
    ;;
  start) ;;
  *) printf '%s\n' 'Usage: isolated-server.sh start|stop' >&2; exit 2 ;;
esac

umask 077
mkdir -p "$private/logs" "$private/fixed-model"
test -f "$jar"
set -- -jar /perf/arte.jar
fixture=
if test "${ARTE_PERF_LOCAL_HTTP_MODEL:-false}" = true; then
  test "${ARTE_PERF_FIXED_MODEL:-false}" = false
  fixture=LocalHttpModel
elif test "${ARTE_PERF_FIXED_MODEL:-false}" = true; then
  fixture=FixedModel
fi
if test -n "$fixture"; then
  test -f "$private/fixed-model/com/arte/performance/$fixture.class"
  set -- -Dloader.path=/perf/fixture "-Dloader.main=com.arte.performance.$fixture" \
    -cp /perf/arte.jar org.springframework.boot.loader.launch.PropertiesLauncher
fi
test "$(docker port "$mysql_container" 3306/tcp)" = "127.0.0.1:${ARTE_PERF_MYSQL_HOST_PORT:-3306}"
db_user=${ARTE_PERF_DB_USER:-arte_test_u}
case "$db_user" in arte_test_u|arte_perf_p01) ;; *) exit 2 ;; esac
password_file=${ARTE_PERF_DB_PASSWORD_FILE:-"$private/mysql-password"}
test -s "$password_file"
{
  printf 'ARTE_DB_USERNAME=%s\n' "$db_user"
  printf 'ARTE_DB_PASSWORD=%s\n' "$(cat "$password_file")"
} > "$private/mysql-runtime.env"
docker network create --internal "$network" >/dev/null
docker network connect --alias perf-mysql "$network" "$mysql_container"
database=perf-mysql:3306
if test -n "${ARTE_PERF_DB_DELAY_MS:-}"; then
  docker run -d --pull never --name "$delay_container" --network "$network" \
    -e "ARTE_PERF_DEFER_DELAY=${ARTE_PERF_DEFER_DELAY:-false}" \
    --mount "type=bind,src=$repo/docs/performance/tools/mysql-delay.mjs,dst=/perf/mysql-delay.mjs,readonly" \
    node:22-alpine node /perf/mysql-delay.mjs "$ARTE_PERF_DB_DELAY_MS" >/dev/null
  database="$delay_container:3306"
fi
docker run -d --pull never --name "$redis_container" --network "$network" \
  redis:7.4-alpine redis-server --save "" --appendonly no >/dev/null
docker run -d --pull never --name "$backend_container" --network "container:$redis_container" \
  --env-file "$private/mysql-runtime.env" \
  -e "ARTE_DB_R2DBC_URL=r2dbc:mysql://$database/arte_test_performance?sslMode=REQUIRED&connectionTimeZone=Asia/Shanghai&forceConnectionTimeZoneToSession=true" \
  -e "ARTE_DB_R2DBC_MAX_SIZE=${ARTE_PERF_DB_POOL_SIZE:-4}" \
  -e "SPRING_R2DBC_POOL_MAXACQUIRETIME=${ARTE_PERF_DB_ACQUIRE_TIMEOUT:-3s}" \
  -e ARTE_LOG_PATH=/perf/logs -e TZ=Asia/Shanghai \
  --mount "type=bind,src=$jar,dst=/perf/arte.jar,readonly" \
  --mount "type=bind,src=$private/logs,dst=/perf/logs" \
  -e "ARTE_PERF_FIXED_MODEL=${ARTE_PERF_FIXED_MODEL:-false}" \
  -e "ARTE_PERF_LOCAL_HTTP_MODEL=${ARTE_PERF_LOCAL_HTTP_MODEL:-false}" \
  --mount "type=bind,src=$private/fixed-model,dst=/perf/fixture,readonly" \
  eclipse-temurin:21-jre-noble java "$@" \
  --server.port=12637 --spring.webflux.base-path=/arte \
  --arte.homepage.website.loadWhenStart=false \
  --arte.ai.enabled=true --arte.article.writing.enabled=true \
  --arte.ai-local-embedding.provider=disabled \
  --arte.article.search.elasticsearch.enabled=false --arte.article.search.semantic.enabled=false \
  --arte.ai.automation.enabled=false \
  --arte.ai.automation.agent-enabled=false --arte.ai-events.transport=local \
  --arte.ai.vision.enabled=false --arte.ai.image-generation.enabled=false \
  --arte.article.attachments.storage=local --arte.ai.images.storage=local \
  --arte.observability.ai-http.enabled=true "--arte.observability.sql-log.enabled=${ARTE_PERF_SQL_LOG:-true}" \
  --arte.observability.sql-log.slow-threshold=0ms --arte.observability.sql-log.log-bind-values=false >/dev/null
