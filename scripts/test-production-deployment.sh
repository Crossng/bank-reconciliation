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

printf "%s\n" "INSERT INTO reconciliation_batch (business_date) VALUES ('2099-12-30');" |
    "${compose[@]}" exec -T db sh -ec '
        export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
        exec mysql --protocol=socket -uroot bank_reconciliation
    '

original="${RECON_SECRETS_DIR}/original backup.sql"
relocated="${RECON_SECRETS_DIR}/recovery/renamed backup.sql"
bash deploy/db.sh backup "${original}" --project "${COMPOSE_PROJECT_NAME}"
mkdir -p "$(dirname "${relocated}")"
cp -- "${original}" "${relocated}"
cp -- "${original}.sha256" "${relocated}.sha256"

"${recovery[@]}" up -d --no-build --pull never --wait --wait-timeout 120 db
printf '%s\n' '-- synthetic modification' >> "${relocated}"
restore_log="${RECON_SECRETS_DIR}/restore-negative.log"
if bash deploy/db.sh restore-empty "${relocated}" --project "${recovery_project}" > "${restore_log}" 2>&1; then
    echo "Restore accepted a modified copy while the original backup was still present." >&2
    exit 1
fi
grep -F 'Backup checksum does not match the selected SQL file.' "${restore_log}" || { cat "${restore_log}"; exit 1; }

cp -- "${original}" "${relocated}"
bash deploy/db.sh restore-empty "${relocated}" --project "${recovery_project}"
restored_date="$("${recovery[@]}" exec -T db sh -ec '
    export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
    exec mysql --protocol=socket -uroot -NB bank_reconciliation
' <<'SQL'
SELECT business_date FROM reconciliation_batch;
SQL
)"
[ "${restored_date}" = '2099-12-30' ]
echo "Restore verified the renamed SQL file and recovered the synthetic batch."
