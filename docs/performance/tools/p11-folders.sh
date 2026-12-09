#!/bin/sh
set -eu

repo=$(git rev-parse --show-toplevel)
cd "$repo"
local_dir=docs/performance/.local/P11
tools=docs/performance/tools
: "${ARTE_PERF_LOGIN_USER:?Set the local owner account}"
: "${ARTE_PERF_READER_USER:?Set the local reader account}"

case "${1:-}" in
  setup|verify)
    docker run --rm --pull never --network container:arte-performance-redis \
      --mount "type=bind,src=$repo,dst=/repo,readonly" \
      --mount "type=bind,src=$repo/$local_dir,dst=/repo/$local_dir" \
      -w /repo -e ARTE_PERF_LOGIN_USER -e ARTE_PERF_READER_USER \
      node:22-alpine node "$tools/p11-folders.mjs" "$1"
    ;;
  measure)
    name=${2:?Supply a new label for the results}
    samples=${3:-20}
    case "$name" in *[!A-Za-z0-9_-]*|'') exit 2 ;; esac
    export ARTE_PERF_LOGIN_PASSWORD_FILE="$local_dir/login-password"
    for concurrency in 1 4; do
      output="$local_dir/$name-$concurrency"
      sh "$tools/run-baseline.sh" "$local_dir/scenarios.json" "$output.json" "$samples" "$concurrency"
      set --
      for log in "$output.logs"/sql*.log*; do
        if test -f "$log"; then set -- "$@" "$log"; fi
      done
      python3 -B "$tools/summarize.py" "$output.json" --sql "$@" --http "$output.logs/info.log" \
        --slowest-sql > "$output-summary.json"
    done
    ;;
  *) printf '%s\n' 'Usage: p11-folders.sh setup|verify|measure LABEL [SAMPLES]' >&2; exit 2 ;;
esac
