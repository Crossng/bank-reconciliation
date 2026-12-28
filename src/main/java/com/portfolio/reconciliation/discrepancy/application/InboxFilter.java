package com.portfolio.reconciliation.discrepancy.application;

import com.portfolio.reconciliation.discrepancy.domain.Discrepancy.Kind;
import java.time.LocalDate;

public record InboxFilter(LocalDate businessDate, Kind kind, String transactionId) {}
