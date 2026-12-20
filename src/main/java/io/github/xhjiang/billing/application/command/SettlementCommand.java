package io.github.xhjiang.billing.application.command;

import io.github.xhjiang.billing.domain.pricing.TokenUsage;

import java.time.Instant;
import java.util.Objects;

/** 重试应复用同一份用量和上游完成时间。 */
public record SettlementCommand(
        long userId, String requestId, String provider, TokenUsage usage, Instant completedAt) {
    public SettlementCommand {
        Objects.requireNonNull(requestId);
        Objects.requireNonNull(completedAt);
        if (usage.total() == 0) {
            throw new IllegalArgumentException("无用量请确认后释放");
        }
    }
}
