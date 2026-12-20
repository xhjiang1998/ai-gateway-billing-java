package io.github.xhjiang.billing.support;

import static java.math.BigDecimal.ONE;
import static java.math.BigDecimal.ZERO;

import io.github.xhjiang.billing.domain.model.BillingRequest;
import io.github.xhjiang.billing.domain.pricing.PricingPlan;
import io.github.xhjiang.billing.domain.pricing.TokenUsage;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

public final class BillingFixtures {
    private BillingFixtures() {}

    public static final Instant TIME = Instant.parse("2026-12-14T02:00:00Z");
    public static final Clock CLOCK = Clock.fixed(TIME, ZoneOffset.UTC);
    public static final PricingPlan PLAN =
            new PricingPlan(
                    new BigDecimal("0.10"),
                    new BigDecimal("0.30"),
                    new BigDecimal("0.02"),
                    ZERO,
                    false,
                    ZERO,
                    ZERO,
                    ONE);
    public static final TokenUsage ACTUAL = TokenUsage.chat(1000, 400, 200);
    public static final TokenUsage EMPTY = TokenUsage.chat(0, 0, 0);

    public static BillingRequest sample(long userId, String callId) {
        String template =
                "{\"model\":\"chat-demo\",\"max_tokens\":1000,\"messages\":[{\"role\":\"user\",\"content\":\"\"}]}";
        // 填充 ASCII 以固定请求大小，避免把中文字符数误当作字节数。
        String body = template.replace("\"\"", "\"" + "x".repeat(2997 - template.length()) + "\"");
        return BillingRequest.fromBody(userId, "key001", callId, "chat-demo", body, 1000);
    }
}
