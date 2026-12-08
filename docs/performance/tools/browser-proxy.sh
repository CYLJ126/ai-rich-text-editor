#!/bin/sh
set -eu
container=arte-performance-browser-proxy
repo=$(git rev-parse --show-toplevel)
case "${1:-}" in
  stop) docker rm -f "$container" >/dev/null 2>&1 || true ;;
  start)
    docker run -d --pull never --name "$container" -p 127.0.0.1:18090:8080 \
      --mount "type=bind,src=$repo/docs/performance/browser/nginx.conf,dst=/etc/nginx/conf.d/default.conf,readonly" \
      nginx:1.27-alpine >/dev/null
    docker network connect arte-performance-p01 "$container"
    ;;
  *) exit 2 ;;
esac
