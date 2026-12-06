package com.portfolio.reconciliation.discrepancy.domain;

import com.portfolio.reconciliation.shared.domain.BusinessException;
import com.portfolio.reconciliation.shared.domain.BusinessException.Type;
import java.math.BigDecimal;
import java.time.LocalDate;

public record Discrepancy(
        long id,
        LocalDate businessDate,
        String transactionId,
        Kind kind,
        BigDecimal internalAmount,
        String internalCurrency,
        BigDecimal channelAmount,
        String channelCurrency,
        Status status,
        String submittedBy
) {
    public void verifySubmission() {
        requireStatus(Status.OPEN);
    }

    public void verifyReview(String actor) {
        requireStatus(Status.IN_REVIEW);
        if (actor.equals(submittedBy)) {
            throw new BusinessException(Type.FORBIDDEN, "SELF_REVIEW_DENIED", "The submitter cannot review their own case");
        }
    }

    private void requireStatus(Status expected) {
        if (status != expected) {
            throw new BusinessException(Type.CONFLICT, "INVALID_TRANSITION",
                    "Operation requires discrepancy status " + expected);
        }
    }

    public enum Kind {
        INTERNAL_ONLY, CHANNEL_ONLY, AMOUNT_MISMATCH, CURRENCY_MISMATCH
    }

    public enum Status {
        OPEN, IN_REVIEW, CLOSED
    }
}
