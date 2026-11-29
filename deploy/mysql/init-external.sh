#!/bin/sh
set -eu

if [ "$#" -eq 0 ] || [ -z "$1" ]; then
    echo "Usage: $0 DATABASE [mysql client options]" >&2
    exit 2
fi
database=$1
shift

mysql_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
backend_dir="$mysql_dir/../../backend"
schema=$(mktemp)
trap 'rm -f "$schema"' 0

append_sql() {
    cat "$1"
    printf '\n'
}

{
    append_sql "$mysql_dir/sql/arte-base-ddl-mysql.sql"
    append_sql "$mysql_dir/sql/arte-home-ddl-mysql.sql"
    append_sql "$mysql_dir/sql/arte-home-dml-mysql.sql"
    append_sql "$mysql_dir/sql/arte-rbac-ddl-mysql.sql"
    append_sql "$mysql_dir/sql/arte-rbac-dml-mysql.sql"

    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            "SOURCE /arte-schema/"*";")
                path=${line#SOURCE /arte-schema/}
                path=${path%;}
                module=${path%%/*}
                append_sql "$backend_dir/arte-$module/scripts/${path#*/}"
                ;;
            *)
                printf '%s\n' "$line"
                ;;
        esac
    done < "$mysql_dir/sql/arte-current-schema.sql"
} > "$schema"

mysql "$@" --batch --skip-force --database="$database" < "$schema"
