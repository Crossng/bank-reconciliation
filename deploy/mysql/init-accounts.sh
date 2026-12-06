#!/bin/sh

(
    set -eu

    app_password=$(cat /run/secrets/mysql-app)
    migration_password=$(cat /run/secrets/mysql-migrator)

    validate_password() {
        case "$1" in
            *[!0-9a-fA-F]*) return 1 ;;
        esac
        [ "${#1}" -ge 32 ] && [ "${#1}" -le 64 ]
    }

    if ! validate_password "$app_password" || ! validate_password "$migration_password" || [ "$app_password" = "$migration_password" ]; then
        echo "Supply distinct 32–64 character hexadecimal credentials for MySQL service accounts." >&2
        exit 1
    fi

    export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
    mysql --protocol=socket -uroot <<SQL
CREATE USER 'recon_app'@'%' IDENTIFIED BY '$app_password' REQUIRE SSL;
CREATE USER 'recon_migrator'@'%' IDENTIFIED BY '$migration_password' REQUIRE SSL;
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES
    ON bank_reconciliation.* TO 'recon_migrator'@'%';
SQL
)
