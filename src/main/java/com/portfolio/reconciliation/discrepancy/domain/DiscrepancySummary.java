package com.portfolio.reconciliation.discrepancy.domain;

public record DiscrepancySummary(
        long totalCount,
        long openCount,
        long inReviewCount,
        long closedCount,
        long internalOnlyCount,
        long channelOnlyCount,
        long amountMismatchCount,
        long currencyMismatchCount
) {
    public boolean resolved() {
        return openCount == 0 && inReviewCount == 0;
    }
}
