package io.github.xhjiang.billing.demo;

import static java.math.BigDecimal.ONE;
import static java.math.BigDecimal.ZERO;

import io.github.xhjiang.billing.application.command.SettlementCommand;
import io.github.xhjiang.billing.application.port.Ledger;
import io.github.xhjiang.billing.application.port.ModelProvider;
import io.github.xhjiang.billing.application.port.ProviderAttempt;
import io.github.xhjiang.billing.application.port.ProviderOutcome;
import io.github.xhjiang.billing.application.result.BillingReceipt;
import io.github.xhjiang.billing.application.service.BillingService;
import io.github.xhjiang.billing.application.service.ModelGateway;
import io.github.xhjiang.billing.domain.exception.InsufficientQuotaException;
import io.github.xhjiang.billing.domain.model.AccountSnapshot;
import io.github.xhjiang.billing.domain.model.BalanceHold;
import io.github.xhjiang.billing.domain.model.BillingRequest;
import io.github.xhjiang.billing.domain.pricing.PricingPlan;
import io.github.xhjiang.billing.domain.pricing.TokenUsage;
import io.github.xhjiang.billing.infrastructure.memory.MemoryLedger;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;

/** 在 IntelliJ IDEA 中直接运行 main。所有请求和价格都是可复现的模拟数据。 */
public final class BillingDemo {
    private static final PricingPlan PLAN =
            new PricingPlan(
                    new BigDecimal("0.10"),
                    new BigDecimal("0.30"),
                    new BigDecimal("0.02"),
                    ZERO,
                    false,
                    ZERO,
                    ZERO,
                    ONE);
    private static final TokenUsage ACTUAL = TokenUsage.chat(1000, 400, 200);
    private static final TokenUsage EMPTY = TokenUsage.chat(0, 0, 0);

    private static BillingRequest sample(long userId, String callId) {
        String template =
                "{\"model\":\"chat-demo\",\"max_tokens\":1000,\"messages\":[{\"role\":\"user\",\"content\":\"\"}]}";
        // 填充 ASCII 以固定请求大小，避免把中文字符数误当作字节数。
        String body = template.replace("\"\"", "\"" + "x".repeat(2997 - template.length()) + "\"");
        return BillingRequest.fromBody(userId, "key001", callId, "chat-demo", body, 1000);
    }

    public static void main(String[] args) {
        MemoryLedger ledger = new MemoryLedger();
        ledger.open(1001, ONE, ONE);
        Clock clock = Clock.systemUTC();
        BillingService billing = new BillingService(ledger, clock);
        BalanceHold firstHold = billing.reserve(sample(1001, "A"), PLAN).hold();
        print("A 预扣", ledger);
        BalanceHold secondHold = billing.reserve(sample(1001, "B"), PLAN).hold();
        print("B 预扣", ledger);
        try {
            billing.reserve(sample(1001, "C"), PLAN);
        } catch (InsufficientQuotaException ex) {
            print("C 拒绝", ledger);
        }
        SettlementCommand command =
                new SettlementCommand(1001, firstHold.requestId(), "mock", ACTUAL, clock.instant());
        billing.settle(command);
        print("A 结算", ledger);
        billing.settle(command);
        print("A 重放", ledger);
        billing.release(1001, secondHold.requestId());
        print("B 释放", ledger);

        // 另一个用户的完整模型调用。第一次尝试限流，第二次尝试成功。
        ledger.open(1002, ONE, ONE);
        ModelGateway gateway = new ModelGateway(billing, clock);
        List<ModelProvider> providers =
                List.of(
                        requestId ->
                                new ProviderAttempt(
                                        "mock-a", ProviderOutcome.RETRY_BEFORE_COMMIT, EMPTY, 0),
                        requestId ->
                                new ProviderAttempt(
                                        "mock-b", ProviderOutcome.COMPLETE, ACTUAL, 800));
        for (int i = 0; i < 2; i++) {
            BillingReceipt receipt = gateway.execute(sample(1002, "turn-1"), PLAN, providers);
            System.out.printf(
                    "用户 1002  重放=%s  上游尝试=%d  账单数=%d  余额=%.3f%n",
                    receipt.replayed(),
                    receipt.attempts(),
                    ledger.snapshot(1002).bills(),
                    ledger.snapshot(1002).balance());
        }
    }

    private static void print(String event, Ledger ledger) {
        AccountSnapshot snapshot = ledger.snapshot(1001);
        System.out.printf(
                "%s  余额 %.3f  冻结 %.3f  可用 %.3f  账单 %d%n",
                event,
                snapshot.balance(),
                snapshot.frozen(),
                snapshot.available(),
                snapshot.bills());
    }
}
