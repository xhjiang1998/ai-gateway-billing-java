package io.github.xhjiang.billing.domain.model;

import io.github.xhjiang.billing.domain.pricing.TokenUsage;

import java.math.BigDecimal;
import java.util.Objects;

public record BillingRecord(
        String provider, TokenUsage usage, BigDecimal costBasis, BigDecimal cost) {
    public BillingRecord {
        Objects.requireNonNull(usage);
        if (provider.isBlank() || costBasis.signum() < 0 || cost.signum() < 0) {
            throw new IllegalArgumentException("供应商或账单金额无效");
        }
    }
}
