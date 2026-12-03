#!/bin/sh
set -eu

if [ "$#" -lt 3 ]; then
    echo 'Usage: capture-recovery-checkpoint.sh DATABASE TARGET_SERVER_UUID OUTPUT_FILE [mysql client options]' >&2
    exit 2
fi
schema=$1
target=$2
output=$3
shift 3

if ! printf '%s\n' "$schema" | grep -Eq '^[a-zA-Z0-9_]+$' ||
   ! printf '%s\n' "$target" | grep -Eq '^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$'; then
    echo 'Invalid database or recovery target UUID' >&2
    exit 2
fi

checkpoint=$(mysql "$@" --batch --raw --skip-column-names --database="$schema" -e \
    "SELECT CONCAT('source=', @@GLOBAL.server_uuid, CHAR(10), 'gtid=', REPLACE(@@GLOBAL.gtid_executed, CHAR(10), '')) WHERE @@GLOBAL.gtid_mode = 'ON' AND @@GLOBAL.enforce_gtid_consistency = 'ON' AND @@GLOBAL.log_bin = 1")
if ! printf '%s\n' "$checkpoint" | grep -Eq '^gtid=[a-f0-9]+-' ||
   printf '%s\n' "$checkpoint" | grep -Fxq "source=$target"; then
    echo 'Source checkpoint unavailable or recovery target is the source' >&2
    exit 1
fi

umask 077
set -C
printf 'format=1\ndatabase=%s\ntarget=%s\n%s\n' "$schema" "$target" "$checkpoint" > "$output"
