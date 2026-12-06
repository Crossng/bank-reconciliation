#!/bin/sh

set -eu

export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
mysql --protocol=socket -uroot <<'SQL'
GRANT SELECT, INSERT, UPDATE ON bank_reconciliation.reconciliation_batch TO 'recon_app'@'%';
GRANT SELECT, INSERT, UPDATE ON bank_reconciliation.discrepancy TO 'recon_app'@'%';
GRANT SELECT, INSERT ON bank_reconciliation.statement_import TO 'recon_app'@'%';
GRANT SELECT, INSERT ON bank_reconciliation.statement_entry TO 'recon_app'@'%';
GRANT SELECT, INSERT ON bank_reconciliation.discrepancy_audit TO 'recon_app'@'%';
REVOKE IF EXISTS SELECT, INSERT, UPDATE ON bank_reconciliation.* FROM 'recon_app'@'%';
SQL
