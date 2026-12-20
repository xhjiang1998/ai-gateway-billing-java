package io.github.xhjiang.billing.domain.model;

import static java.math.BigDecimal.ZERO;

import io.github.xhjiang.billing.domain.exception.InsufficientQuotaException;
import io.github.xhjiang.billing.domain.pricing.PricingPlan;

import java.math.BigDecimal;
import java.time.Instant;

/** 用户账户。冻结只占用额度，入账时才改变余额和累计消费。 */
public record BillingAccount(long userId, BigDecimal balance, BigDecimal spent, BigDecimal rate) {
    public BillingAccount {
        if (userId <= 0 || balance.signum() < 0 || spent.signum() < 0 || rate.signum() <= 0) {
            throw new IllegalArgumentException("账户、金额或倍率错误");
        }
        balance = balance.setScale(12);
        spent = spent.setScale(12);
        rate = rate.setScale(12);
    }

    public BalanceHold reserve(
            String requestId,
            BillingRequest request,
            PricingPlan plan,
            BigDecimal frozen,
            Instant now) {
        if (request.userId() != userId) {
            throw new IllegalArgumentException("请求与账户不匹配");
        }
        BigDecimal amount = plan.estimate(request.bodyBytes(), request.maxOutput(), rate);
        if (availableAfter(frozen).compareTo(amount) < 0) {
            throw new InsufficientQuotaException();
        }
        return new BalanceHold(
                requestId, request, plan, rate, amount, HoldStatus.OPEN, ZERO, ZERO, now, null);
    }

    public BigDecimal availableAfter(BigDecimal frozen) {
        if (frozen.signum() < 0) {
            throw new IllegalArgumentException("冻结金额不能为负");
        }
        return balance.subtract(frozen).max(ZERO);
    }

    public BillingAccount debit(BigDecimal amount) {
        if (amount.signum() < 0 || amount.compareTo(balance) > 0) {
            throw new IllegalArgumentException("扣款金额超出范围");
        }
        return new BillingAccount(userId, balance.subtract(amount), spent.add(amount), rate);
    }
}
