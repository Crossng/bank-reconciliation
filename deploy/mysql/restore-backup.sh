#!/usr/bin/env bash
set -eu

admin_password=$(cat /run/secrets/mysql-root)
mysql_admin() {
    MYSQL_PWD="$admin_password" mysql --protocol=socket -uroot -BN "$@" </dev/null
}

coproc RESTORE_LOCK {
    export MYSQL_PWD="$admin_password"
    exec mysql --protocol=socket -uroot -BN --unbuffered --skip-reconnect
}
lock_input=${RESTORE_LOCK[1]}
lock_output=${RESTORE_LOCK[0]}

lock_query() {
    printf '%s\n' "$1" >&"$lock_input" && IFS= read -r -t 15 lock_result <&"$lock_output"
}

if ! lock_query "SELECT GET_LOCK('bank_reconciliation.restore', 0);"; then
    echo "Could not acquire the MySQL restore lock." >&2
    exit 1
fi
if [ "$lock_result" != 1 ]; then
    echo "Another recovery is in progress for this MySQL instance." >&2
    exit 2
fi

owns_restore_lock() {
    lock_query "SELECT IS_USED_LOCK('bank_reconciliation.restore') = CONNECTION_ID();" && [ "$lock_result" = 1 ]
}

destination_empty() {
    objects=$(mysql_admin -e "
        SELECT (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'bank_reconciliation')
             + (SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = 'bank_reconciliation')
             + (SELECT COUNT(*) FROM information_schema.EVENTS WHERE EVENT_SCHEMA = 'bank_reconciliation')
        FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = 'bank_reconciliation'") || return 1
    [ "$objects" = 0 ]
}

valid_token() {
    [[ "$1" =~ ^[0-9a-f]{16}$ ]]
}

remove_stage() {
    local restore_token="$1" stage_name sessions session_id
    valid_token "$restore_token" && owns_restore_lock || return 1
    stage_name="reconrestore$restore_token"

    # Prevent new logins, then disconnect any import left running by a killed wrapper.
    mysql_admin -e "DROP USER IF EXISTS '$stage_name'@'localhost'" || return 1
    sessions=$(mysql_admin -e "SELECT ID FROM information_schema.PROCESSLIST WHERE USER = '$stage_name'") || return 1
    for session_id in $sessions; do
        [[ "$session_id" =~ ^[0-9]+$ ]] || return 1
        if ! mysql_admin -e "KILL CONNECTION $session_id"; then
            [ "$(mysql_admin -e "SELECT COUNT(*) FROM information_schema.PROCESSLIST
                WHERE ID = $session_id AND USER = '$stage_name'")" = 0 ] || return 1
        fi
    done
    mysql_admin -e "DROP DATABASE IF EXISTS \`$stage_name\`" || return 1
    mysql_admin -e "DELETE FROM recon_recovery_control.active_restore WHERE slot = 1 AND token = '$restore_token'"
}

mysql_admin -e '
    CREATE DATABASE IF NOT EXISTS recon_recovery_control;
    CREATE TABLE IF NOT EXISTS recon_recovery_control.active_restore (
        slot TINYINT PRIMARY KEY CHECK (slot = 1),
        token CHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
    ) ENGINE=InnoDB;'
previous=$(mysql_admin -e 'SELECT token FROM recon_recovery_control.active_restore WHERE slot = 1')
if [ -n "$previous" ]; then
    if ! remove_stage "$previous"; then
        echo "Could not clear the interrupted restore. Its recovery record was retained." >&2
        exit 1
    fi
    echo "Cleaned up an interrupted recovery from this MySQL instance." >&2
fi

if [ "${1:-restore}" = cleanup ]; then
    echo "No interrupted recovery remains on this MySQL instance."
    exit 0
fi

if ! destination_empty; then
    echo "Recovery database must be empty." >&2
    exit 2
fi

token=$(mysql_admin -e 'SELECT LOWER(HEX(RANDOM_BYTES(8)))')
valid_token "$token" || { echo "Could not allocate a restore schema." >&2; exit 1; }
stage="reconrestore$token"
restore_password=$(mysql_admin -e 'SELECT LOWER(HEX(RANDOM_BYTES(24)))')
case "$restore_password" in
    ''|*[!0-9a-f]*) echo "Could not allocate a restore password." >&2; exit 1 ;;
esac
[ "${#restore_password}" -eq 48 ] || exit 1
cleanup() {
    result=$?
    trap - EXIT
    if ! remove_stage "$token"; then
        echo "Could not clear the temporary restore objects. Retry after MySQL is ready." >&2
        result=1
    fi
    exit "$result"
}

# Record the exact temporary object names before creating either of them.
mysql_admin -e "INSERT INTO recon_recovery_control.active_restore (slot, token) VALUES (1, '$token')"
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

mysql_admin -e "CREATE DATABASE \`$stage\`"
mysql_admin -e "CREATE USER '$stage'@'localhost' IDENTIFIED BY '$restore_password'"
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
if ! owns_restore_lock; then
    echo "The MySQL restore lock was lost before committing the recovery." >&2
    exit 1
fi
# InnoDB moves all tables in one statement or leaves the destination untouched.
mysql_admin -e "$rename"
