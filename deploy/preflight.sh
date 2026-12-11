#!/usr/bin/env bash
set -euo pipefail

SECRETS_DIR="${RECON_SECRETS_DIR:-$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/secrets}"
ERRORS=0

fail() {
    echo "[FAIL] $1" >&2
    ERRORS=$((ERRORS + 1))
}

pass() {
    echo "[PASS] $1"
}

warn() {
    echo "[WARN] $1"
}

file_mode() {
    if stat -c '%a' "$1" >/dev/null 2>&1; then
        stat -c '%a' "$1"
    else
        stat -f '%Lp' "$1"
    fi
}

check_restricted_secret_mode() {
    local path="$1"
    local name="$2"
    local mode
    mode="$(file_mode "${path}")"
    local dec=$((8#${mode}))
    local other=$((dec & 7))
    local group_write=$((dec & 16))
    if [ "${other}" -ne 0 ] || [ "${group_write}" -ne 0 ]; then
        fail "Secret ${name} has overly permissive mode ${mode} (expected 600/400 or non-group-writable 640/440 with no world access)"
    else
        pass "Secret ${name} permissions are restricted (mode ${mode})"
    fi
}

check_restricted_dir_mode() {
    local path="$1"
    local mode
    mode="$(file_mode "${path}")"
    local dec=$((8#${mode}))
    local other=$((dec & 7))
    local group_write=$((dec & 16))
    if [ "${other}" -ne 0 ] || [ "${group_write}" -ne 0 ]; then
        fail "Secrets directory ${path} has overly permissive mode ${mode} (expected 700 or 750 with no world access)"
    else
        pass "Secrets directory permissions are restricted (mode ${mode})"
    fi
}

echo "=== Bank Reconciliation Pre-Launch Preflight Check ==="
echo "Secrets directory: ${SECRETS_DIR}"

if command -v docker >/dev/null 2>&1 && docker compose version >/dev/null 2>&1; then
    pass "Docker and Docker Compose are available"
else
    fail "Docker or Docker Compose is not installed"
fi

if [ ! -d "${SECRETS_DIR}" ]; then
    fail "Secrets directory does not exist: ${SECRETS_DIR}"
else
    check_restricted_dir_mode "${SECRETS_DIR}"

    for secret in mysql-root mysql-app mysql-migrator accounts tls-cert.pem tls-key.pem; do
        path="${SECRETS_DIR}/${secret}"
        if [ ! -s "${path}" ]; then
            fail "Missing or empty secret file: ${path}"
        else
            pass "Found non-empty secret: ${secret}"
            if [ "${secret}" != "tls-cert.pem" ]; then
                check_restricted_secret_mode "${path}" "${secret}"
            fi
        fi
    done

    if [ -s "${SECRETS_DIR}/mysql-app" ] && [ -s "${SECRETS_DIR}/mysql-migrator" ]; then
        app_pw="$(tr -d '\r\n' < "${SECRETS_DIR}/mysql-app")"
        mig_pw="$(tr -d '\r\n' < "${SECRETS_DIR}/mysql-migrator")"
        if [[ ! "${app_pw}" =~ ^[0-9a-fA-F]{32,64}$ ]]; then
            fail "mysql-app must be 32-64 hexadecimal characters"
        elif [[ ! "${mig_pw}" =~ ^[0-9a-fA-F]{32,64}$ ]]; then
            fail "mysql-migrator must be 32-64 hexadecimal characters"
        elif [ "${app_pw}" = "${mig_pw}" ]; then
            fail "mysql-app and mysql-migrator must use distinct passwords"
        else
            pass "MySQL service account passwords satisfy length, hex, and distinctness rules"
        fi
    fi

    if [ -s "${SECRETS_DIR}/accounts" ]; then
        has_op=0
        has_rev=0
        line_no=0
        declare -A seen_users=()
        while IFS= read -r raw || [ -n "${raw}" ]; do
            line_no=$((line_no + 1))
            line="$(printf '%s' "${raw}" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
            [ -z "${line}" ] && continue
            [[ "${line}" == \#* ]] && continue
            read -r user role hash extra <<< "${line}" || true
            if [ -n "${extra:-}" ] || [[ ! "${user:-}" =~ ^[a-z][a-z0-9._-]{1,63}$ ]] \
                || [[ ! "${role:-}" =~ ^(OPERATOR|REVIEWER)$ ]] \
                || [[ ! "${hash:-}" =~ ^\$2[aby]\$1[0-4]\$[./A-Za-z0-9]{53}$ ]]; then
                fail "Invalid account format on accounts line ${line_no}"
                continue
            fi
            if [ -n "${seen_users[${user}]+x}" ]; then
                fail "Duplicate username '${user}' on accounts line ${line_no}"
            fi
            seen_users["${user}"]=1
            [ "${role}" = "OPERATOR" ] && has_op=1
            [ "${role}" = "REVIEWER" ] && has_rev=1
        done < "${SECRETS_DIR}/accounts"
        if [ "${has_op}" -eq 1 ] && [ "${has_rev}" -eq 1 ]; then
            pass "Production accounts file is valid and includes both OPERATOR and REVIEWER roles"
        else
            fail "Production accounts file must define at least one OPERATOR and one REVIEWER"
        fi
    fi

    if [ -s "${SECRETS_DIR}/tls-cert.pem" ] && [ -s "${SECRETS_DIR}/tls-key.pem" ]; then
        if command -v openssl >/dev/null 2>&1; then
            if openssl x509 -in "${SECRETS_DIR}/tls-cert.pem" -checkend 604800 -noout >/dev/null 2>&1; then
                pass "TLS certificate is valid for at least the next 7 days"
            else
                fail "TLS certificate is expired or expires within 7 days"
            fi
            cert_pub="$(openssl x509 -in "${SECRETS_DIR}/tls-cert.pem" -pubkey -noout 2>/dev/null || true)"
            key_pub="$(openssl pkey -in "${SECRETS_DIR}/tls-key.pem" -pubout 2>/dev/null || true)"
            if [ -n "${cert_pub}" ] && [ "${cert_pub}" = "${key_pub}" ]; then
                pass "TLS certificate and private key match"
            else
                fail "TLS certificate and private key do not match"
            fi
        else
            warn "openssl is not installed; skipped TLS certificate verification"
        fi
    fi
fi

if [ "${ERRORS}" -gt 0 ]; then
    echo "=== Preflight FAILED with ${ERRORS} error(s). Resolve before launch. ===" >&2
    exit 1
fi
echo "=== Preflight PASSED. Ready for deployment. ==="
