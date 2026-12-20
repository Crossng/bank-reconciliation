#!/usr/bin/env bash
set -euo pipefail

if [ "$(id -u)" -ne 0 ]; then
    echo "Run this test as a Linux administrator to assign synthetic secret ownership." >&2
    exit 1
fi

cd "$(dirname "${BASH_SOURCE[0]}")/.."
export RECON_IMAGE_TAG="${RECON_IMAGE_TAG:-ci-production}"
export HTTPS_BIND=127.0.0.1
export HTTPS_PORT="${HTTPS_PORT:-18460}"
test_id="$(openssl rand -hex 5)"
RECON_SECRETS_DIR="$(mktemp -d)"
export COMPOSE_PROJECT_NAME="bank-reconciliation-deploy-${test_id}"
export RECON_SECRETS_DIR
compose=(docker compose -f deploy/compose.yaml)
recovery_project="${COMPOSE_PROJECT_NAME}-restore"
recovery=("${compose[@]}" -p "${recovery_project}")

cleanup() {
    local result=$?
    trap - EXIT
    if [ "${result}" -ne 0 ]; then
        "${compose[@]}" logs --tail 80 db db-accounts migrate db-permissions app proxy || true
    fi
    "${recovery[@]}" down --volumes || true
    "${compose[@]}" down --volumes || true
    rm -rf -- "${RECON_SECRETS_DIR}"
    exit "${result}"
}
trap cleanup EXIT

umask 077
for name in mysql-root mysql-app mysql-migrator; do
    openssl rand -hex 24 > "${RECON_SECRETS_DIR}/${name}"
done
openssl req -x509 -nodes -newkey rsa:2048 -sha256 -days 30 -subj '/CN=localhost' \
    -addext 'subjectAltName=DNS:localhost,IP:127.0.0.1' \
    -keyout "${RECON_SECRETS_DIR}/tls-key.pem" -out "${RECON_SECRETS_DIR}/tls-cert.pem" >/dev/null 2>&1
{
    printf 'ci-operator OPERATOR '
    printf '%s\n' 'ci-operator-fixture-password' | docker run --rm -i --network none \
        "bank-reconciliation:${RECON_IMAGE_TAG}" --hash-password
    printf 'ci-reviewer REVIEWER '
    printf '%s\n' 'ci-reviewer-fixture-password' | docker run --rm -i --network none \
        "bank-reconciliation:${RECON_IMAGE_TAG}" --hash-password
} > "${RECON_SECRETS_DIR}/accounts"

chown 10001:10001 "${RECON_SECRETS_DIR}/mysql-app"
negative_log="${RECON_SECRETS_DIR}/preflight-negative.log"
if bash deploy/preflight.sh > "${negative_log}" 2>&1; then
    echo "Preflight accepted unreadable production secret mounts." >&2
    exit 1
fi
grep -F 'Cannot read mounted secret mysql-migrator as UID 10001' "${negative_log}" || { cat "${negative_log}"; exit 1; }
grep -F 'Cannot read mounted secret accounts as UID 10001' "${negative_log}" || { cat "${negative_log}"; exit 1; }

chown 10001:10001 "${RECON_SECRETS_DIR}/accounts" "${RECON_SECRETS_DIR}/mysql-migrator"
bash deploy/preflight.sh
"${compose[@]}" up -d --no-build --pull never --wait --wait-timeout 150
"${compose[@]}" run --rm --no-deps --pull never -T db-accounts </dev/null

health_url="https://127.0.0.1:${HTTPS_PORT}/healthz"
cert="${RECON_SECRETS_DIR}/tls-cert.pem"
curl -fsS --max-time 10 --cacert "${cert}" "${health_url}"
curl -fsSI --max-time 10 --cacert "${cert}" "${health_url}" >/dev/null
printf '\nProduction deployment passed with restricted Linux secret permissions.\n'

database_sql() {
    "${compose[@]}" -p "$1" exec -T db sh -ec '
        export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
        exec mysql --protocol=socket -uroot -NB bank_reconciliation
    '
}

database_sql "${COMPOSE_PROJECT_NAME}" <<'SQL'
INSERT INTO reconciliation_batch (business_date) VALUES ('2099-12-30');
INSERT INTO discrepancy (business_date, transaction_id, kind, internal_amount, status)
VALUES ('2099-12-30', 'SYNTHETIC-RESTORE', 'INTERNAL_ONLY', 12.34, 'IN_REVIEW');
INSERT INTO discrepancy_audit (discrepancy_id, from_status, to_status, actor, note)
VALUES (LAST_INSERT_ID(), 'OPEN', 'IN_REVIEW', 'ci-operator', 'Synthetic restore check');
SQL

original="${RECON_SECRETS_DIR}/original backup.sql"
relocated="${RECON_SECRETS_DIR}/recovery/renamed backup.sql"
bash deploy/db.sh backup "${original}" --project "${COMPOSE_PROJECT_NAME}"
mkdir -p "$(dirname "${relocated}")"
cp -- "${original}" "${relocated}"

"${recovery[@]}" up -d --no-build --pull never --wait --wait-timeout 120 db
restore_log="${RECON_SECRETS_DIR}/restore-negative.log"
expect_restore_failure() {
    local expected="$1"
    shift
    if bash deploy/db.sh restore-empty "$1" --project "${recovery_project}" "${@:2}" > "${restore_log}" 2>&1; then
        echo "Restore unexpectedly succeeded for $1 (expected: ${expected})." >&2
        exit 1
    fi
    grep -F "${expected}" "${restore_log}" || { cat "${restore_log}"; exit 1; }
}

expect_restore_failure 'Backup checksum file is missing.' "${relocated}"
printf '%s\n' 'synthetic invalid checksum' > "${relocated}.sha256"
expect_restore_failure 'invalid SHA-256 record.' "${relocated}" --allow-unverified

cp -- "${original}.sha256" "${relocated}.sha256"
printf '%s\n' '-- synthetic modification' >> "${relocated}"
expect_restore_failure 'Backup checksum does not match the selected SQL file.' "${relocated}" --allow-unverified

invalid="${RECON_SECRETS_DIR}/recovery/invalid.sql"
cp -- "${original}" "${invalid}"
# Fail after the dump has created its tables and populated the staged transaction batch.
printf '%s\n' 'SELECT * FROM synthetic_missing_restore_table;' >> "${invalid}"
sha256sum -- "${invalid}" > "${invalid}.sha256"
expect_restore_failure 'synthetic_missing_restore_table' "${invalid}"
untouched="$(database_sql "${recovery_project}" <<'SQL'
SELECT (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'bank_reconciliation')
     + (SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME LIKE 'reconrestore%')
     + (SELECT COUNT(*) FROM mysql.user WHERE user LIKE 'reconrestore%');
SQL
)"
[ "${untouched}" = '0' ]
echo "Failed import left the recovery database empty and removed its temporary schema and account."

cp -- "${original}" "${relocated}"
bash deploy/db.sh restore-empty "${relocated}" --project "${recovery_project}"
restored_data="$(database_sql "${recovery_project}" <<'SQL'
SELECT CONCAT_WS('|', b.business_date, d.transaction_id, d.internal_amount, d.status, a.actor, a.note)
FROM reconciliation_batch b
JOIN discrepancy d ON d.business_date = b.business_date
JOIN discrepancy_audit a ON a.discrepancy_id = d.id;
SQL
)"
[ "${restored_data}" = '2099-12-30|SYNTHETIC-RESTORE|12.34|IN_REVIEW|ci-operator|Synthetic restore check' ]

count_foreign_keys() {
    database_sql "$1" <<'SQL'
SELECT COUNT(DISTINCT TABLE_NAME, CONSTRAINT_NAME) FROM information_schema.KEY_COLUMN_USAGE
WHERE TABLE_SCHEMA = 'bank_reconciliation' AND REFERENCED_TABLE_SCHEMA = 'bank_reconciliation';
SQL
}

foreign_keys="$(count_foreign_keys "${recovery_project}")"
original_foreign_keys="$(count_foreign_keys "${COMPOSE_PROJECT_NAME}")"
[ "${foreign_keys}" -gt 0 ]
[ "${foreign_keys}" = "${original_foreign_keys}" ]
expect_restore_failure 'Recovery database must be empty.' "${relocated}"
echo "Restore recovered the synthetic batch, discrepancy, audit record and ${foreign_keys} foreign keys."

"${recovery[@]}" up -d --no-build --pull never --wait --wait-timeout 150 app
"${recovery[@]}" exec -T app curl --fail --silent --max-time 4 http://127.0.0.1:8080/actuator/health/readiness
printf '\nRecovery application passed readiness with the restored Flyway history.\n'
expect_restore_failure 'Stop the recovery app and wait for its migration to finish before restoring.' "${relocated}"
