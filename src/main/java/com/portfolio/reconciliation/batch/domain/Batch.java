package com.portfolio.reconciliation.batch.domain;

import java.time.Instant;
import java.time.LocalDate;

public record Batch(
        LocalDate businessDate,
        Status status,
        int attemptCount,
        int differenceCount,
        String lastError,
        Instant updatedAt
) {
    public enum Status {
        WAITING, FAILED, SUCCEEDED
    }
}
