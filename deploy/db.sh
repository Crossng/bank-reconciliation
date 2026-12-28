#!/usr/bin/env bash
set -euo pipefail

usage() {
    echo "Usage: $0 <backup|restore-empty> <sql-file-path> [--project <name>] [--env-file <file>] [--allow-unverified]" >&2
    echo "       $0 restore-cleanup [--project <name>] [--env-file <file>]" >&2
    exit 1
}

[ $# -lt 1 ] && usage

ACTION="$1"
shift
case "${ACTION}" in
    backup|restore-empty)
        [ $# -ge 1 ] && [ -n "$1" ] || usage
        TARGET_PATH="$1"
        shift
        ;;
    restore-cleanup) ;;
    *) usage ;;
esac

PROJECT="bank-reconciliation-release"
ENV_FILE=""
ALLOW_UNVERIFIED=0

while [ $# -gt 0 ]; do
    case "$1" in
        --project)
            [ "$#" -ge 2 ] || usage
            PROJECT="$2"
            shift 2
            ;;
        --env-file)
            [ "$#" -ge 2 ] || usage
            ENV_FILE="$2"
            shift 2
            ;;
        --allow-unverified)
            [ "${ACTION}" = "restore-empty" ] || usage
            ALLOW_UNVERIFIED=1
            shift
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

require_recovery_stopped() {
    local running
    running="$(docker "${COMPOSE_ARGS[@]}" ps --status running --quiet app migrate)"
    if [ -n "${running}" ]; then
        echo "Stop the recovery app and wait for its migration to finish before restoring." >&2
        return 1
    fi
}

verify_backup_checksum() {
    local checksum_file="$1"
    local backup_file="$2"
    local -a lines=()
    local line expected actual

    if [ ! -e "${checksum_file}" ] && [ ! -L "${checksum_file}" ]; then
        if [ "${ALLOW_UNVERIFIED}" -eq 1 ]; then
            echo "Restoring a legacy backup without a checksum." >&2
            return 0
        fi
        echo "Backup checksum file is missing. Use --allow-unverified only for a trusted legacy backup." >&2
        return 1
    fi
    if [ ! -f "${checksum_file}" ]; then
        echo "Backup checksum must be a regular file." >&2
        return 1
    fi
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
    line="${line%$'\r'}"
    if [[ ! "${line}" =~ ^([[:xdigit:]]{64})([[:blank:]]|$) ]]; then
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
        if [ -e "${TARGET_PATH}" ] || [ -L "${TARGET_PATH}" ] || [ -e "${TARGET_PATH}.sha256" ] || [ -L "${TARGET_PATH}.sha256" ]; then
            echo "Backup destination already exists: ${TARGET_PATH}" >&2
            exit 1
        fi
        if ! command -v sha256sum >/dev/null 2>&1; then
            echo "sha256sum is required to create a verified backup." >&2
            exit 1
        fi
        directory="$(dirname -- "${TARGET_PATH}")"
        filename="${TARGET_PATH##*/}"
        if [ -z "${filename}" ]; then
            echo "Specify a SQL filename for the backup." >&2
            exit 1
        fi
        mkdir -p -- "${directory}"
        staging="$(mktemp -d -- "${directory}/.reconciliation-XXXXXXXX")"
        dump="${staging}/${filename}"
        checksum="${dump}.sha256"
        cleanup_backup() {
            if [[ "${TARGET_PATH}.sha256" -ef "${checksum}" && ! "${TARGET_PATH}" -ef "${dump}" ]]; then
                rm -f -- "${TARGET_PATH}.sha256"
            fi
            rm -f -- "${dump}" "${checksum}"
            rmdir -- "${staging}"
        }
        trap cleanup_backup EXIT
        docker "${COMPOSE_ARGS[@]}" exec -T db sh -ec '
            export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
            exec mysqldump --protocol=socket -uroot --single-transaction --quick --no-tablespaces \
                --set-gtid-purged=OFF --skip-add-drop-table --default-character-set=utf8mb4 bank_reconciliation
        ' > "${dump}"
        if [ ! -s "${dump}" ]; then
            echo "MySQL returned an empty backup." >&2
            exit 1
        fi
        (cd -- "${staging}" && sha256sum -- "${filename}") > "${checksum}"
        # Publish the checksum first. A new SQL file is visible only with its checksum.
        ln -T -- "${checksum}" "${TARGET_PATH}.sha256"
        ln -T -- "${dump}" "${TARGET_PATH}"
        echo "Backup and SHA-256 saved to ${TARGET_PATH} (mode 600)"
        ;;
    restore-empty)
        if [ ! -f "${TARGET_PATH}" ]; then
            echo "Backup file does not exist or is not a regular file: ${TARGET_PATH}" >&2
            exit 1
        fi
        umask 077
        snapshot_dir="$(mktemp -d)"
        snapshot="${snapshot_dir}/backup.sql"
        trap 'rm -f -- "${snapshot}"; rmdir -- "${snapshot_dir}"' EXIT
        : > "${snapshot}"
        exec {snapshot_input}< "${snapshot}"
        exec {snapshot_output}> "${snapshot}"
        # Unlink before copying so the kernel reclaims SQL even after a forced exit.
        rm -- "${snapshot}"
        rmdir -- "${snapshot_dir}"
        trap - EXIT
        cat -- "${TARGET_PATH}" >&"${snapshot_output}"
        exec {snapshot_output}>&-
        snapshot_fd="/proc/$$/fd/${snapshot_input}"
        if [ ! -s "${snapshot_fd}" ]; then
            echo "Backup file is empty: ${TARGET_PATH}" >&2
            exit 1
        fi
        verify_backup_checksum "${TARGET_PATH}.sha256" "${snapshot_fd}"
        require_recovery_stopped
        docker "${COMPOSE_ARGS[@]}" exec -T db bash -ec "$(< "${SCRIPT_DIR}/mysql/restore-backup.sh")" <&"${snapshot_input}"
        echo "Restored ${TARGET_PATH} into the empty recovery database."
        ;;
    restore-cleanup)
        require_recovery_stopped
        docker "${COMPOSE_ARGS[@]}" exec -T db bash -ec "$(< "${SCRIPT_DIR}/mysql/restore-backup.sh")" -- cleanup </dev/null
        ;;
esac
