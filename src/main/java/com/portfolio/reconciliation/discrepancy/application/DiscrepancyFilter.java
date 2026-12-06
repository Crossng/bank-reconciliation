package com.portfolio.reconciliation.discrepancy.application;

import com.portfolio.reconciliation.discrepancy.domain.Discrepancy.Kind;
import com.portfolio.reconciliation.discrepancy.domain.Discrepancy.Status;

public record DiscrepancyFilter(Status status, Kind kind, String transactionId) {}
