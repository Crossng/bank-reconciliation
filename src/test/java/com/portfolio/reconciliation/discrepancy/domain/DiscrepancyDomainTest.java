package com.portfolio.reconciliation.discrepancy.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.reconciliation.shared.domain.BusinessException;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class DiscrepancyDomainTest {

    @Test
    void enforcesStateTransitionsAndFourEyesReview() {
        var open = sample(Discrepancy.Status.OPEN, null);
        open.verifySubmission();
        assertThatThrownBy(() -> open.verifyReview("reviewer"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("IN_REVIEW");

        var inReview = sample(Discrepancy.Status.IN_REVIEW, "alice");
        inReview.verifyReview("bob");
        assertThatThrownBy(() -> inReview.verifyReview("alice"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("submitter cannot review");
        assertThatThrownBy(inReview::verifySubmission)
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("OPEN");
    }

    @Test
    void normalizesCurrencyExposureScaleAndSummaryResolutionFlag() {
        var exposure = new CurrencyExposure("CNY", new BigDecimal("10"), new BigDecimal("4.5"), new BigDecimal("5.5"));
        assertThat(exposure.internalTotal()).hasToString("10.00");
        assertThat(exposure.channelTotal()).hasToString("4.50");
        assertThat(exposure.netDifference()).hasToString("5.50");

        var unresolved = new DiscrepancySummary(4, 1, 1, 2, 1, 1, 1, 1);
        var resolved = new DiscrepancySummary(4, 0, 0, 4, 1, 1, 1, 1);
        assertThat(unresolved.resolved()).isFalse();
        assertThat(resolved.resolved()).isTrue();
    }

    private static Discrepancy sample(Discrepancy.Status status, String submittedBy) {
        return new Discrepancy(
                1L, LocalDate.of(2026, 12, 6), "TX-001", Discrepancy.Kind.AMOUNT_MISMATCH,
                new BigDecimal("100.00"), "CNY", new BigDecimal("99.99"), "CNY", status, submittedBy);
    }
}
