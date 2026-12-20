#!/usr/bin/env bash
set -euo pipefail

usage() {
    echo "Usage: $0 <backup|restore-empty> <sql-file-path> [--project <name>] [--env-file <file>]" >&2
    exit 1
}

[ $# -lt 2 ] && usage

ACTION="$1"
TARGET_PATH="$2"
shift 2

PROJECT="bank-reconciliation-release"
ENV_FILE=""

while [ $# -gt 0 ]; do
    case "$1" in
        --project)
            PROJECT="$2"
            shift 2
            ;;
        --env-file)
            ENV_FILE="$2"
            shift 2
            ;;
        *)
            usage
            ;;
    esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPOSE_ARGS=(compose)
if [ -n "${ENV_FILE}" ]; then
    COMPOSE_ARGS+=(--env-file "${ENV_FILE}")
fi
COMPOSE_ARGS+=(-p "${PROJECT}" -f "${SCRIPT_DIR}/compose.yaml")

verify_backup_checksum() {
    local checksum_file="$1"
    local backup_file="$2"
    local -a lines=()
    local line expected actual

    if ! command -v sha256sum >/dev/null 2>&1; then
        echo "sha256sum is required to verify the supplied backup checksum." >&2
        return 1
    fi
    if ! mapfile -t lines < "${checksum_file}" || [ "${#lines[@]}" -ne 1 ]; then
        echo "Backup checksum file must contain exactly one SHA-256 record." >&2
        return 1
    fi
    # GNU sha256sum prefixes an escaped filename record with a backslash.
    line="${lines[0]#\\}"
    if [[ ! "${line}" =~ ^([[:xdigit:]]{64})[[:blank:]] ]]; then
        echo "Backup checksum file has an invalid SHA-256 record." >&2
        return 1
    fi
    expected="${BASH_REMATCH[1],,}"
    actual="$(sha256sum < "${backup_file}")" || return 1
    if [ "${actual%% *}" != "${expected}" ]; then
        echo "Backup checksum does not match the selected SQL file." >&2
        return 1
    fi
}

case "${ACTION}" in
    backup)
        umask 077
        if [ -e "${TARGET_PATH}" ]; then
            echo "Backup destination already exists: ${TARGET_PATH}" >&2
            exit 1
        fi
        mkdir -p "$(dirname "${TARGET_PATH}")"
        TMP_FILE="$(dirname "${TARGET_PATH}")/.reconciliation-$$.tmp"
        trap 'rm -f "${TMP_FILE}"' EXIT
        : > "${TMP_FILE}"
        chmod 600 "${TMP_FILE}"
        docker "${COMPOSE_ARGS[@]}" exec -T db sh -ec '
            export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
            exec mysqldump --protocol=socket -uroot --single-transaction --quick --no-tablespaces \
                --set-gtid-purged=OFF --skip-add-drop-table --default-character-set=utf8mb4 bank_reconciliation
        ' > "${TMP_FILE}"
        if [ ! -s "${TMP_FILE}" ]; then
            echo "MySQL returned an empty backup." >&2
            exit 1
        fi
        chmod 600 "${TMP_FILE}"
        mv "${TMP_FILE}" "${TARGET_PATH}"
        chmod 600 "${TARGET_PATH}"
        trap - EXIT
        if command -v sha256sum >/dev/null 2>&1; then
            sha256sum "${TARGET_PATH}" > "${TARGET_PATH}.sha256"
            chmod 600 "${TARGET_PATH}.sha256"
        fi
        echo "Backup saved to ${TARGET_PATH} (mode 600)"
        ;;
    restore-empty)
        if [ ! -f "${TARGET_PATH}" ]; then
            echo "Backup file does not exist or is not a regular file: ${TARGET_PATH}" >&2
            exit 1
        fi
        exec {backup_fd}< "${TARGET_PATH}"
        # Keep the selected file open across verification and import.
        if [ ! -s "/proc/self/fd/${backup_fd}" ]; then
            echo "Backup file does not exist or is empty: ${TARGET_PATH}" >&2
            exit 1
        fi
        if [ -e "${TARGET_PATH}.sha256" ] || [ -L "${TARGET_PATH}.sha256" ]; then
            verify_backup_checksum "${TARGET_PATH}.sha256" "/proc/self/fd/${backup_fd}"
        fi
        running="$(docker "${COMPOSE_ARGS[@]}" ps --status running --quiet app migrate)"
        if [ -n "${running}" ]; then
            echo "Stop the recovery app and wait for its migration to finish before restoring." >&2
            exit 1
        fi
        docker "${COMPOSE_ARGS[@]}" exec -T db sh -ec '
            export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
            tables=$(mysql --protocol=socket -uroot -NBe "SHOW TABLES" bank_reconciliation)
            if [ -n "$tables" ]; then
                echo "Recovery database must be empty." >&2
                exit 2
            fi
            exec mysql --protocol=socket -uroot --default-character-set=utf8mb4 bank_reconciliation
        ' <&"${backup_fd}"
        echo "Restored ${TARGET_PATH} into the empty recovery database."
        ;;
    *)
        usage
        ;;
esac
