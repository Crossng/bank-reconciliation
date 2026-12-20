#!/bin/sh
set -eu

admin_password=$(cat /run/secrets/mysql-root)
mysql_admin() {
    MYSQL_PWD="$admin_password" mysql --protocol=socket -uroot -BN "$@" </dev/null
}

destination_empty() {
    objects=$(mysql_admin -e "
        SELECT (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'bank_reconciliation')
             + (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = 'bank_reconciliation')
             + (SELECT COUNT(*) FROM information_schema.EVENTS WHERE EVENT_SCHEMA = 'bank_reconciliation')
        FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = 'bank_reconciliation'") || return 1
    [ "$objects" = 0 ]
}

if ! destination_empty; then
    echo "Recovery database must be empty." >&2
    exit 2
fi

token=$(mysql_admin -e 'SELECT LOWER(HEX(RANDOM_BYTES(8)))')
case "$token" in
    ''|*[!0-9a-f]*) echo "Could not allocate a restore schema." >&2; exit 1 ;;
esac
[ "${#token}" -eq 16 ] || exit 1
stage="reconrestore$token"
restore_password=$(mysql_admin -e 'SELECT LOWER(HEX(RANDOM_BYTES(24)))')
case "$restore_password" in
    ''|*[!0-9a-f]*) echo "Could not allocate a restore password." >&2; exit 1 ;;
esac
[ "${#restore_password}" -eq 48 ] || exit 1
schema_created=0
account_created=0

cleanup() {
    result=$?
    trap - EXIT
    if [ "$account_created" -eq 1 ]; then
        mysql_admin -e "DROP USER '$stage'@'localhost'" || result=1
    fi
    if [ "$schema_created" -eq 1 ]; then
        mysql_admin -e "DROP DATABASE \`$stage\`" || result=1
    fi
    exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

mysql_admin -e "CREATE DATABASE \`$stage\`"
schema_created=1
mysql_admin -e "CREATE USER '$stage'@'localhost' IDENTIFIED BY '$restore_password'"
account_created=1
mysql_admin -e "GRANT SELECT, INSERT, CREATE, ALTER, DROP, INDEX, REFERENCES, LOCK TABLES
                ON \`$stage\`.* TO '$stage'@'localhost'"

# Import with permissions confined to the temporary schema.
MYSQL_PWD="$restore_password" mysql --protocol=socket --user="$stage" \
    --default-character-set=utf8mb4 --binary-mode --local-infile=0 "$stage"

required=$(mysql_admin -e "
    SELECT COUNT(*) FROM information_schema.TABLES
    WHERE TABLE_SCHEMA = '$stage' AND TABLE_TYPE = 'BASE TABLE' AND ENGINE = 'InnoDB'
      AND TABLE_NAME IN ('flyway_schema_history', 'reconciliation_batch', 'statement_import',
                         'statement_entry', 'discrepancy', 'discrepancy_audit')")
unsupported=$(mysql_admin -e "
    SELECT (SELECT COUNT(*) FROM information_schema.TABLES
            WHERE TABLE_SCHEMA = '$stage' AND (TABLE_TYPE <> 'BASE TABLE' OR ENGINE <> 'InnoDB'))
         + (SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = '$stage')
         + (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = '$stage')
         + (SELECT COUNT(*) FROM information_schema.EVENTS WHERE EVENT_SCHEMA = '$stage')")
if [ "$required" -ne 6 ] || [ "$unsupported" -ne 0 ]; then
    echo "Backup does not contain the expected reconciliation tables or contains unsupported database objects." >&2
    exit 1
fi

tables=$(mysql_admin -e "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = '$stage' ORDER BY TABLE_NAME")
rename='RENAME TABLE '
separator=''
while IFS= read -r name; do
    case "$name" in
        ''|*[!a-z0-9_]*) echo "Unsupported table name in backup." >&2; exit 1 ;;
    esac
    rename="$rename$separator\`$stage\`.\`$name\` TO bank_reconciliation.\`$name\`"
    separator=', '
done <<EOF
$tables
EOF

if ! destination_empty; then
    echo "Recovery database must be empty." >&2
    exit 2
fi
# InnoDB moves all tables in one statement or leaves the destination untouched.
mysql_admin -e "$rename"
