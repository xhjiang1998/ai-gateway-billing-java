package io.github.xhjiang.billing.domain.model;

import java.math.BigDecimal;

public record AccountSnapshot(
        BigDecimal balance,
        BigDecimal frozen,
        BigDecimal spent,
        int bills,
        BigDecimal basis,
        BigDecimal overage) {
    public BigDecimal available() {
        return balance.subtract(frozen);
    }
}
