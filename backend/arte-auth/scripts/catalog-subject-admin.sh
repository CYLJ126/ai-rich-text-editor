#!/usr/bin/env bash
# Stateful operator commands for the pre-registered directory service principal.
set -euo pipefail
if [[ $# -ne 3 || ! -f "$1" ]]; then
    echo 'Usage: bash catalog-subject-admin.sh mysql-options-file database status|enable|disable|enable-client|disable-client' >&2
    exit 2
fi
operation=$3
case "$operation" in
    status) change='' ;;
    disable) change="UPDATE arte_oauth_catalog_subject SET enabled=FALSE, security_epoch=security_epoch+1 WHERE client_id='arte-catalog-check' AND enabled=TRUE;" ;;
    enable) change="UPDATE arte_oauth_catalog_subject SET enabled=TRUE WHERE client_id='arte-catalog-check' AND enabled=FALSE;" ;;
    disable-client) change="UPDATE arte_oauth_client_state SET enabled=FALSE, disable_epoch=disable_epoch+1 WHERE client_id='arte-catalog-check' AND enabled=TRUE;" ;;
    enable-client) change="UPDATE arte_oauth_client_state SET enabled=TRUE WHERE client_id='arte-catalog-check' AND enabled=FALSE;" ;;
    *) echo 'Unknown catalog operator command' >&2; exit 2 ;;
esac
mysql --defaults-extra-file="$1" --database="$2" --batch <<SQL
$change
SELECT s.subject_id, s.client_id, s.tenant_id, s.workspace_id, s.enabled AS subject_enabled, s.security_epoch,
       c.enabled AS client_enabled, c.disable_epoch
FROM arte_oauth_catalog_subject s JOIN arte_oauth_client_state c ON c.client_id=s.client_id
WHERE s.client_id='arte-catalog-check';
SQL
