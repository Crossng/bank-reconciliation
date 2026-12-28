#!/usr/bin/env bash
set -euo pipefail

if [ "$(id -u)" -ne 0 ]; then
    echo "Run as a Linux administrator to assign synthetic secret ownership." >&2
    exit 1
fi

cd "$(dirname "$0")/.."
rows=${RECON_STRESS_ROWS:-200000}
if [[ ! "$rows" =~ ^[0-9]{6}$ ]] || [ "$rows" -lt 100000 ] || [ "$rows" -gt 240000 ]; then
    echo "RECON_STRESS_ROWS must be between 100000 and 240000." >&2
    exit 1
fi
export RECON_IMAGE_TAG=${RECON_IMAGE_TAG:-ci-production}
fixture="$(mktemp -d)"
test_id="$(openssl rand -hex 6)"
source_project="recon-stress-$test_id-source"
recovery_project="recon-stress-$test_id-target"
export RECON_SECRETS_DIR="$fixture/secrets"
mkdir -m 700 "$RECON_SECRETS_DIR" "$fixture/tmp"
export TMPDIR="$fixture/tmp"
override="$fixture/stress.compose.yaml"
cat > "$override" <<'YAML'
services:
  db:
    cpus: 2.0
    mem_limit: 1g
    restart: 'no'
YAML

compose() {
    local project="$1"
    shift
    docker compose -f deploy/compose.yaml -f "$override" -p "$project" "$@"
}

cleanup() {
    local result=$?
    trap - EXIT
    if [ "$result" -ne 0 ]; then
        for log in "$fixture"/*.log; do
            [ ! -f "$log" ] || tail -n 35 "$log"
        done
        compose "$recovery_project" logs --tail 25 db || true
    fi
    compose "$recovery_project" down --volumes || result=1
    compose "$source_project" down --volumes || result=1
    rm -rf -- "$fixture"
    exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

umask 077
for name in mysql-root mysql-app mysql-migrator; do
    openssl rand -hex 24 > "$RECON_SECRETS_DIR/$name"
done
chown 10001:10001 "$RECON_SECRETS_DIR/mysql-migrator"

mysql_in() {
    local project="$1"
    shift
    compose "$project" exec -T db sh -ec '
        export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
        exec mysql --protocol=socket -uroot -NB "$@"
    ' mysql "$@"
}

snapshot_stats() {
    mysql_in "$1" -e "SELECT COUNT(*), SUM(OCTET_LENGTH(note)), SUM(CRC32(note)), MIN(id), MAX(id)
                     FROM bank_reconciliation.discrepancy_audit"
}

compose "$source_project" up -d --no-build --pull never --wait --wait-timeout 120 db
for task in db-accounts migrate; do
    compose "$source_project" run --rm --no-deps --pull never -T "$task" </dev/null
done

mysql_in "$source_project" bank_reconciliation <<SQL
INSERT INTO reconciliation_batch (business_date) VALUES ('2099-12-29');
INSERT INTO discrepancy (business_date, transaction_id, kind, internal_amount)
VALUES ('2099-12-29', 'SYNTHETIC-STRESS', 'INTERNAL_ONLY', 12.34);
INSERT INTO discrepancy_audit (discrepancy_id, from_status, to_status, actor, note)
WITH digits AS (
    SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
    UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9
)
SELECT 1, 'OPEN', 'IN_REVIEW', 'synthetic-operator',
       RPAD(CONCAT('synthetic-', a.n, b.n, c.n, d.n, e.n, f.n, '|'), 476,
            SHA2(CONCAT(a.n, b.n, c.n, d.n, e.n, f.n), 256))
FROM digits a CROSS JOIN digits b CROSS JOIN digits c
CROSS JOIN digits d CROSS JOIN digits e CROSS JOIN digits f
LIMIT $rows;
SQL

expected="$(snapshot_stats "$source_project")"
[ "${expected%%$'\t'*}" = "$rows" ]
backup="$fixture/stress.sql"
bash deploy/db.sh backup "$backup" --project "$source_project"
size="$(stat -c '%s' "$backup")"
[ "$size" -ge 50000000 ]
[ "$size" -le 145000000 ]
printf 'Synthetic SQL bytes: %s. Expected audit count, bytes, CRC32 sum, min and max ID: %s\n' "$size" "$expected"
compose "$source_project" down --volumes

paused="$fixture/stress-paused.sql"
cp -- "$backup" "$paused"
printf '\nDO SLEEP(120);\n' >> "$paused"
sha256sum -- "$paused" > "$paused.sha256"

compose "$recovery_project" up -d --no-build --pull never --wait --wait-timeout 120 db
container="$(compose "$recovery_project" ps --quiet db)"
[ "$(docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}}' "$container")" = "$recovery_project" ]
docker inspect --format 'Recovery MySQL limit: {{.HostConfig.NanoCpus}} nano CPUs, {{.HostConfig.Memory}} bytes.' "$container"
mysql_in "$recovery_project" -e 'CREATE DATABASE reconrestore0000000000000000'

empty_target() {
    [ "$(mysql_in "$recovery_project" -e "SELECT COUNT(*) FROM information_schema.TABLES
           WHERE TABLE_SCHEMA = 'bank_reconciliation'")" = 0 ]
}

assert_clean() {
    [ "$(mysql_in "$recovery_project" -e "
        SELECT (SELECT COUNT(*) FROM recon_recovery_control.active_restore)
             + (SELECT COUNT(*) FROM information_schema.SCHEMATA
                WHERE SCHEMA_NAME LIKE 'reconrestore%' AND SCHEMA_NAME <> 'reconrestore0000000000000000')
             + (SELECT COUNT(*) FROM mysql.user WHERE user LIKE 'reconrestore%')
             + (SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE USER LIKE 'reconrestore%')")" = 0 ]
    [ "$(mysql_in "$recovery_project" -e "SELECT COUNT(*) FROM information_schema.SCHEMATA
           WHERE SCHEMA_NAME = 'reconrestore0000000000000000'")" = 1 ]
}

wait_for_pause() {
    for ((attempt=0; attempt<75; attempt++)); do
        if [ "$(mysql_in "$recovery_project" -e "SELECT COUNT(*) FROM information_schema.PROCESSLIST
                 WHERE USER LIKE 'reconrestore%' AND INFO LIKE 'DO SLEEP(120)%'")" = 1 ]; then
            return 0
        fi
        sleep 1
    done
    echo "Restore did not reach the interruption point." >&2
    return 1
}

time bash deploy/db.sh restore-empty "$paused" --project "$recovery_project" > "$fixture/server-kill.log" 2>&1 &
restore_pid=$!
wait_for_pause
empty_target
if bash deploy/db.sh restore-cleanup --project "$recovery_project" > "$fixture/concurrent.log" 2>&1; then
    echo "A second process acquired the active recovery lock." >&2
    exit 1
fi
grep -F 'Another recovery is in progress' "$fixture/concurrent.log"
docker kill --signal=KILL "$container"
if wait "$restore_pid"; then
    echo "Restore unexpectedly succeeded after MySQL was killed." >&2
    exit 1
fi
compose "$recovery_project" up -d --no-build --pull never --wait --wait-timeout 120 db
empty_target
[ "$(mysql_in "$recovery_project" -e 'SELECT COUNT(*) FROM recon_recovery_control.active_restore')" = 1 ]
bash deploy/db.sh restore-cleanup --project "$recovery_project"
assert_clean
empty_target
echo "SIGKILL of the isolated MySQL container left the target empty. Explicit cleanup removed the registered stage."

# Launch the same server-side restore helper in an exec process whose PID is known.
pid_file="/tmp/recon-stress-$test_id.pid"
compose "$recovery_project" exec -T db bash -ec '
    printf "%s\n" "$$" > "$1"
    exec bash -ec "$2"
' restore-wrapper "$pid_file" "$(< deploy/mysql/restore-backup.sh)" < "$paused" > "$fixture/wrapper-kill.log" 2>&1 &
restore_pid=$!
wait_for_pause
empty_target
compose "$recovery_project" exec -T db bash -ec '
    read -r restore_pid < "$1"
    [[ "$restore_pid" =~ ^[0-9]+$ ]] && [ "$restore_pid" -gt 1 ]
    kill -KILL "$restore_pid"
    rm -- "$1"
' kill-wrapper "$pid_file"
for ((attempt=0; attempt<15; attempt++)); do
    [ "$(mysql_in "$recovery_project" -e "SELECT IS_FREE_LOCK('bank_reconciliation.restore')")" = 0 ] || break
    sleep 1
done
time bash deploy/db.sh restore-empty "$backup" --project "$recovery_project" 2> "$fixture/retry.log"
grep -F 'Cleaned up an interrupted recovery' "$fixture/retry.log"
if wait "$restore_pid"; then
    echo "Restore unexpectedly succeeded after its server-side wrapper was killed." >&2
    exit 1
fi
assert_clean
actual="$(snapshot_stats "$recovery_project")"
[ "$actual" = "$expected" ]
printf 'Recovered audit count, bytes, CRC32 sum, min and max ID: %s\n' "$actual"
echo "Large restore, two forced terminations, cleanup, lock, and automatic retry passed."
