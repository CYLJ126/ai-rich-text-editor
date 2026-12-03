#!/bin/sh
set -eu

if [ "$#" -lt 2 ] || [ -z "$2" ]; then
    echo "Usage: $0 --check|--apply-after-drain DATABASE [mysql client options]" >&2
    exit 2
fi
mode=$1
database=$2
shift 2

case "$mode" in
    --apply-after-drain)
        mysql_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
        migration="$mysql_dir/../../backend/arte-app/scripts/arte-rbac-session-upgrade-mysql.sql"
        mysql "$@" --batch --skip-force --database="$database" < "$migration"
        ;;
    --check) ;;
    *) echo 'Use --check or --apply-after-drain.' >&2; exit 2 ;;
esac

ready=$(mysql "$@" --batch --skip-force --skip-column-names --database="$database" <<'SQL'
SELECT
    EXISTS (SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'arte_rbac_user' AND COLUMN_NAME = 'security_epoch'
          AND COLUMN_TYPE = 'bigint' AND IS_NULLABLE = 'NO' AND COLUMN_DEFAULT = '0' AND EXTRA = '')
    AND EXISTS (SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'arte_platform_audit' AND COLUMN_NAME = 'details'
          AND DATA_TYPE = 'json' AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL AND EXTRA = '')
    AND EXISTS (SELECT 1 FROM information_schema.TABLE_CONSTRAINTS tc
        JOIN information_schema.CHECK_CONSTRAINTS cc USING (CONSTRAINT_SCHEMA, CONSTRAINT_NAME)
        WHERE tc.TABLE_SCHEMA = DATABASE() AND tc.TABLE_NAME = 'arte_rbac_user'
          AND tc.CONSTRAINT_NAME = 'chk_rbac_user_security_epoch' AND tc.ENFORCED = 'YES'
          AND REGEXP_REPLACE(cc.CHECK_CLAUSE, '[[:space:]`()]+', '') = 'security_epoch>=0');
SQL
)
if [ "$ready" != 1 ]; then
    echo 'ARTE account security schema does not match the required definition.' >&2
    exit 1
fi
echo 'ARTE account security schema verified.'
