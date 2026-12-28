package com.portfolio.reconciliation.shared.domain;

import com.portfolio.reconciliation.shared.domain.BusinessException.Type;
import java.time.LocalDate;

public final class BusinessDates {

    private static final int MIN_YEAR = 1000;
    private static final int MAX_YEAR = 9999;

    private BusinessDates() {}

    public static LocalDate requireValid(LocalDate date) {
        if (date != null && (date.getYear() < MIN_YEAR || date.getYear() > MAX_YEAR)) {
            throw new BusinessException(Type.INVALID_INPUT, "INVALID_DATE", "Year must be between 1000 and 9999");
        }
        return date;
    }
}
