package com.portfolio.reconciliation.discrepancy.domain;

import java.time.Instant;

public record DiscrepancyAudit(
        long id,
        Discrepancy.Status fromStatus,
        Discrepancy.Status toStatus,
        String actor,
        String note,
        Instant occurredAt
) {}
