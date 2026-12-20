package io.github.xhjiang.billing.scenario;

import static io.github.xhjiang.billing.support.BillingFixtures.ACTUAL;
import static io.github.xhjiang.billing.support.BillingFixtures.EMPTY;
import static io.github.xhjiang.billing.support.BillingFixtures.PLAN;
import static io.github.xhjiang.billing.support.BillingFixtures.TIME;
import static io.github.xhjiang.billing.support.BillingFixtures.sample;
import static io.github.xhjiang.billing.support.Checks.check;
import static io.github.xhjiang.billing.support.Checks.eq;

import static java.math.BigDecimal.ONE;

import io.github.xhjiang.billing.domain.pricing.PricingPlan;
import io.github.xhjiang.billing.domain.pricing.TokenUsage;

import java.math.BigDecimal;

public final class PricingScenarios {
    public void prices() {
        check(sample(1, "a").bodyBytes() == 2997, "演示请求长度");
        eq(PLAN.estimate(2997, 1000, ONE), "0.4");
        eq(PLAN.basis(ACTUAL, TIME), "0.128");
        eq(PLAN.basis(new TokenUsage(0, 0, 0, 1000, false), TIME), "0.10");
        PricingPlan plan =
                new PricingPlan(
                        ONE,
                        TWO,
                        new BigDecimal("0.50"),
                        new BigDecimal("1.25"),
                        true,
                        new BigDecimal("0.60"),
                        ONE,
                        new BigDecimal("1.5"));
        eq(plan.basis(new TokenUsage(100, 40, 1000, 200, false), TIME), "0.93");
        eq(plan.basis(new TokenUsage(100, 40, 1000, 200, false), TIME.plusSeconds(36000)), "0.85");
        eq(plan.target(ONE, TWO), "3");
        eq(plan.estimate(2997, 1000, TWO), "9.75");
        check(EMPTY.finish(101, 17, false).equals(new TokenUsage(26, 5, 0, 0, true)), "估算向上取整");
    }

    private static final BigDecimal TWO = BigDecimal.valueOf(2);
}
