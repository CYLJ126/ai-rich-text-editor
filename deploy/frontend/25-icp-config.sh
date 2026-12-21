#!/bin/sh
set -eu

# Only these two public values may enter the double-quoted script literals.
export LC_ALL=C
number=${ARTE_ICP_NUMBER:-}
domains=${ARTE_ICP_DOMAINS:-}
case "$number$domains" in
  *[[:cntrl:]]*|*'"'*|*'\'*|*'<'*|*'>'*)
    echo 'Invalid ICP configuration. Hiding the filing link.' >&2
    number=''
    domains=''
    ;;
esac

printf 'window.__ARTE_ICP__ = {"number":"%s","domains":"%s"};\n' "$number" "$domains" \
  > /usr/share/nginx/html/scripts/arte-icp.js
