#!/bin/sh
set -eu
repo=$(git rev-parse --show-toplevel)
: "${ARTE_PERF_LOGIN_USER:?Set the local application fixture account}"
password_file=${ARTE_PERF_LOGIN_PASSWORD_FILE:-docs/performance/.local/login-password}
case "${2:-}" in
  docs/performance/.local/*.json) ;;
  *) printf '%s\n' 'Use a JSON output path under docs/performance/.local' >&2; exit 2 ;;
esac
run_status=0
docker run --rm --pull never --network container:arte-performance-redis \
  --mount "type=bind,src=$repo,dst=/repo,readonly" \
  --mount "type=bind,src=$repo/docs/performance/.local,dst=/repo/docs/performance/.local" \
  -w /repo -e ARTE_PERF_LOGIN_USER \
  -e "ARTE_PERF_LOGIN_PASSWORD_FILE=$password_file" \
  node:22-alpine node docs/performance/tools/http-baseline.mjs "$@" || run_status=$?
if test -f "$repo/$2"; then
  archive="$repo/${2%.json}.logs"
  mkdir -m 700 "$archive"
  for source in "$repo"/docs/performance/.local/logs/AIRichTextEditor/sql-*.log.gz \
                "$repo"/docs/performance/.local/logs/AIRichTextEditor/*-INFO-*.log.gz \
                "$repo"/docs/performance/.local/logs/sql.log \
                "$repo"/docs/performance/.local/logs/info.log; do
    if test -f "$source"; then cp "$source" "$archive/"; fi
  done
fi
exit "$run_status"
