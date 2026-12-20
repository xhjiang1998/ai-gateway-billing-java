package io.github.xhjiang.billing.domain.model;

import static java.math.BigDecimal.ZERO;

import io.github.xhjiang.billing.domain.exception.IdempotencyConflictException;
import io.github.xhjiang.billing.domain.pricing.PricingPlan;
import io.github.xhjiang.billing.domain.pricing.TokenUsage;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

/** 以 requestId 标识一次冻结。保留预扣时的价格与倍率，过期后仍可迟到结算。 */
public record BalanceHold(
        String requestId,
        BillingRequest request,
        PricingPlan plan,
        BigDecimal rate,
        BigDecimal amount,
        HoldStatus status,
        BigDecimal charged,
        BigDecimal overage,
        Instant createdAt,
        Instant closedAt) {
    public BalanceHold {
        Objects.requireNonNull(requestId);
        Objects.requireNonNull(request);
        Objects.requireNonNull(plan);
        Objects.requireNonNull(status);
        Objects.requireNonNull(createdAt);
        if (amount.signum() <= 0
                || rate.signum() <= 0
                || charged.signum() < 0
                || overage.signum() < 0) {
            throw new IllegalArgumentException("冻结金额或倍率错误");
        }
        if ((status == HoldStatus.OPEN) != (closedAt == null)
                || (status != HoldStatus.SETTLED
                        && (charged.signum() != 0 || overage.signum() != 0))) {
            throw new IllegalArgumentException("冻结状态与关账信息不一致");
        }
    }

    public void verifyReplay(BillingRequest incoming) {
        if (!request.equals(incoming)) {
            throw new IdempotencyConflictException();
        }
    }

    public boolean isFinalized() {
        return status == HoldStatus.SETTLED || status == HoldStatus.RELEASED;
    }

    public Settlement settle(
            String provider,
            TokenUsage usage,
            Instant completedAt,
            BillingAccount account,
            BigDecimal otherHolds,
            Instant now) {
        if (isFinalized()) {
            throw new IllegalStateException("冻结已经终结");
        }
        if (request.userId() != account.userId() || usage.total() == 0) {
            throw new IllegalArgumentException("结算账户不匹配或缺少用量");
        }
        BigDecimal baseCost = plan.basis(usage, completedAt);
        BigDecimal payable = plan.target(baseCost, rate);
        BigDecimal paid = payable.min(account.availableAfter(otherHolds));
        BalanceHold settled = close(HoldStatus.SETTLED, paid, payable.subtract(paid), now);
        return new Settlement(settled, new BillingRecord(provider, usage, baseCost, paid));
    }

    public BalanceHold release(Instant now) {
        return isFinalized() ? this : close(HoldStatus.RELEASED, ZERO, ZERO, now);
    }

    public BalanceHold expire(Instant cutoff, Instant now) {
        if (cutoff.isAfter(now)) {
            throw new IllegalArgumentException("过期边界不能晚于当前时间");
        }
        if (status != HoldStatus.OPEN || !createdAt.isBefore(cutoff)) {
            return this;
        }
        return close(HoldStatus.EXPIRED, ZERO, ZERO, now);
    }

    private BalanceHold close(HoldStatus next, BigDecimal paid, BigDecimal unpaid, Instant now) {
        return new BalanceHold(
                requestId, request, plan, rate, amount, next, paid, unpaid, createdAt, now);
    }
}
