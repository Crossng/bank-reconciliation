package com.portfolio.reconciliation.batch.domain;

import java.time.Instant;
import java.time.LocalDate;

public record StatementImport(
        LocalDate businessDate,
        StatementSource source,
        String contentSha256,
        int rowCount,
        String importedBy,
        Instant importedAt
) {}
