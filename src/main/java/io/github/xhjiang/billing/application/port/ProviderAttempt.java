package io.github.xhjiang.billing.application.port;

import io.github.xhjiang.billing.domain.pricing.TokenUsage;

import java.util.Objects;

public record ProviderAttempt(
        String provider, ProviderOutcome outcome, TokenUsage usage, long emittedBytes) {
    public ProviderAttempt {
        if (provider.isBlank() || emittedBytes < 0) {
            throw new IllegalArgumentException();
        }
        Objects.requireNonNull(outcome);
        Objects.requireNonNull(usage);
        if ((outcome == ProviderOutcome.RETRY_BEFORE_COMMIT || outcome == ProviderOutcome.NO_USAGE)
                && (emittedBytes != 0 || usage.total() != 0)) {
            throw new IllegalArgumentException("已有输出或用量，禁止重试或免费释放");
        }
    }

    public TokenUsage finalUsage(int requestBytes) {
        return usage.finish(requestBytes, emittedBytes, outcome == ProviderOutcome.COMPLETE);
    }
}
