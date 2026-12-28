package com.portfolio.reconciliation.discrepancy.domain;

import java.math.BigDecimal;

public record CurrencyExposure(
        String currency,
        BigDecimal internalTotal,
        BigDecimal channelTotal,
        BigDecimal netDifference
) {
    public CurrencyExposure {
        internalTotal = internalTotal == null ? BigDecimal.ZERO.setScale(2) : internalTotal.setScale(2);
        channelTotal = channelTotal == null ? BigDecimal.ZERO.setScale(2) : channelTotal.setScale(2);
        netDifference = netDifference == null ? BigDecimal.ZERO.setScale(2) : netDifference.setScale(2);
    }
}
