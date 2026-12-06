CREATE TABLE reconciliation_batch (
    business_date DATE PRIMARY KEY,
    status VARCHAR(16) NOT NULL DEFAULT 'WAITING',
    attempt_count INT NOT NULL DEFAULT 0,
    difference_count INT NOT NULL DEFAULT 0,
    last_error VARCHAR(100) NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
        ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT chk_batch_status CHECK (status IN ('WAITING', 'FAILED', 'SUCCEEDED'))
) ENGINE=InnoDB;

CREATE TABLE statement_import (
    business_date DATE NOT NULL,
    source VARCHAR(8) NOT NULL,
    content_sha256 CHAR(64) NOT NULL,
    row_count INT NOT NULL,
    imported_by VARCHAR(64) NOT NULL,
    imported_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (business_date, source),
    FOREIGN KEY (business_date) REFERENCES reconciliation_batch (business_date),
    CONSTRAINT chk_statement_source CHECK (source IN ('INTERNAL', 'CHANNEL')),
    CONSTRAINT chk_statement_row_count CHECK (row_count >= 0)
) ENGINE=InnoDB;

CREATE TABLE statement_entry (
    business_date DATE NOT NULL,
    source VARCHAR(8) NOT NULL,
    transaction_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    amount DECIMAL(19, 2) NOT NULL,
    currency CHAR(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (business_date, source, transaction_id),
    FOREIGN KEY (business_date, source) REFERENCES statement_import (business_date, source),
    CONSTRAINT chk_statement_amount CHECK (amount >= 0)
) ENGINE=InnoDB;

CREATE TABLE discrepancy (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    business_date DATE NOT NULL,
    transaction_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    kind VARCHAR(24) NOT NULL,
    internal_amount DECIMAL(19, 2) NULL,
    internal_currency CHAR(3) NULL,
    channel_amount DECIMAL(19, 2) NULL,
    channel_currency CHAR(3) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    submitted_by VARCHAR(64) NULL,
    UNIQUE KEY uk_discrepancy_transaction (business_date, transaction_id),
    KEY idx_discrepancy_page (business_date, id),
    FOREIGN KEY (business_date) REFERENCES reconciliation_batch (business_date),
    CONSTRAINT chk_discrepancy_kind CHECK (
        kind IN ('INTERNAL_ONLY', 'CHANNEL_ONLY', 'AMOUNT_MISMATCH', 'CURRENCY_MISMATCH')
    ),
    CONSTRAINT chk_discrepancy_status CHECK (status IN ('OPEN', 'IN_REVIEW', 'CLOSED'))
) ENGINE=InnoDB;

CREATE TABLE discrepancy_audit (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    discrepancy_id BIGINT NOT NULL,
    from_status VARCHAR(16) NOT NULL,
    to_status VARCHAR(16) NOT NULL,
    actor VARCHAR(64) NOT NULL,
    note VARCHAR(500) NOT NULL,
    occurred_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_discrepancy_audit (discrepancy_id, id),
    FOREIGN KEY (discrepancy_id) REFERENCES discrepancy (id)
) ENGINE=InnoDB;
