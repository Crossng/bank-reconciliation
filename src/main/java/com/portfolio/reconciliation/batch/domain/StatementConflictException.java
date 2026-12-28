package com.portfolio.reconciliation.batch.domain;

import com.portfolio.reconciliation.shared.domain.BusinessException;

public final class StatementConflictException extends BusinessException {

    private final Statement.Differences differences;

    public StatementConflictException(Statement.Differences differences) {
        super(Type.CONFLICT, "STATEMENT_CONFLICT", "A different statement already exists for this date and source");
        this.differences = differences;
    }

    public Statement.Differences differences() {
        return differences;
    }
}
