#!/bin/sh
set -eu

repo=$(git rev-parse --show-toplevel)
private="$repo/docs/performance/.local"
jar="${ARTE_PERF_JAR:-$repo/backend/arte-app/target/arte-app-boot.jar}"
db_user=${ARTE_PERF_DB_USER:-arte_test_u}
password_file=${ARTE_PERF_DB_PASSWORD_FILE:-"$private/mysql-password"}

case "$db_user" in
  arte_test_u|arte_perf_p01) ;;
  *) printf '%s\n' 'Choose a local performance database account.' >&2; exit 2 ;;
esac
if ! test -s "$password_file" || ! test -f "$jar"; then
  printf '%s\n' 'A local database password file and a built arte-app-boot.jar are required.' >&2
  exit 2
fi
if lsof -t -iTCP:12636 -sTCP:LISTEN >/dev/null; then
  printf '%s\n' 'Port 12636 is occupied. Stop the existing backend before launching the local performance backend.' >&2
  exit 2
fi

cd "$repo"
export ARTE_DB_PASSWORD="$(cat "$password_file")"
export ARTE_LOG_PATH="$private/manual-logs"
printf '%s\n' 'Starting the backend on localhost:12636 with MySQL 127.0.0.1:3306/arte_test_performance.'
exec "${ARTE_PERF_JAVA:-java}" -jar "$jar" \
  --server.address=127.0.0.1 --server.port=12636 --spring.webflux.base-path=/arte \
  --arte.ai.automation.enabled=false --arte.ai.automation.agent-enabled=false \
  "--spring.r2dbc.username=$db_user" \
  '--spring.r2dbc.url=r2dbc:mysql://127.0.0.1:3306/arte_test_performance?sslMode=REQUIRED&connectionTimeZone=Asia/Shanghai&forceConnectionTimeZoneToSession=true'
