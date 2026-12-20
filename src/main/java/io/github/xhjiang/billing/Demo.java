package io.github.xhjiang.billing;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;

import static io.github.xhjiang.billing.Ledger.*;
import static io.github.xhjiang.billing.ModelGateway.*;
import static io.github.xhjiang.billing.Pricing.*;
import static java.math.BigDecimal.*;

/** 在 IntelliJ IDEA 中直接运行 main。所有请求和价格都是可复现的模拟数据。 */
public final class Demo {
    static final Plan PLAN = new Plan(new BigDecimal("0.10"), new BigDecimal("0.30"),
            new BigDecimal("0.02"), ZERO, false, ZERO, ZERO, ONE);
    static final Usage ACTUAL = Usage.chat(1000, 400, 200);
    static final Usage EMPTY = Usage.chat(0, 0, 0);

    static Request sample(long userId, String callId) {
        String template = "{\"model\":\"chat-demo\",\"max_tokens\":1000,\"messages\":[{\"role\":\"user\",\"content\":\"\"}]}";
        // 填充 ASCII 以固定请求大小，避免把中文字符数误当作字节数。
        String body = template.replace("\"\"", "\"" + "x".repeat(2997 - template.length()) + "\"");
        return Request.fromBody(userId, "key001", callId, "chat-demo", body, 1000);
    }

    public static void main(String[] args) {
        MemoryLedger ledger = new MemoryLedger();
        ledger.open(1001, ONE, ONE);
        Clock clock = Clock.systemUTC();
        BillingService billing = new BillingService(ledger, clock);
        Hold a = billing.reserve(sample(1001, "A"), PLAN).hold();
        print("A 预扣", ledger);
        Hold b = billing.reserve(sample(1001, "B"), PLAN).hold();
        print("B 预扣", ledger);
        try {
            billing.reserve(sample(1001, "C"), PLAN);
        } catch (BillingService.InsufficientQuota ex) {
            print("C 拒绝", ledger);
        }
        billing.settle(1001, a.requestId(), "mock", ACTUAL, clock.instant());
        print("A 结算", ledger);
        billing.settle(1001, a.requestId(), "mock", ACTUAL, clock.instant());
        print("A 重放", ledger);
        billing.release(1001, b.requestId());
        print("B 释放", ledger);

        // 另一个用户的完整模型调用。第一次尝试限流，第二次尝试成功。
        ledger.open(1002, ONE, ONE);
        ModelGateway gateway = new ModelGateway(billing, clock);
        List<Provider> providers = List.of(
                id -> new Attempt("mock-a", Outcome.RETRY_BEFORE_COMMIT, EMPTY, 0),
                id -> new Attempt("mock-b", Outcome.COMPLETE, ACTUAL, 800));
        for (int i = 0; i < 2; i++) {
            Receipt receipt = gateway.execute(sample(1002, "turn-1"), PLAN, providers);
            System.out.printf("用户 1002  重放=%s  上游尝试=%d  账单数=%d  余额=%.3f%n",
                    receipt.replayed(), receipt.attempts(), ledger.snapshot(1002).bills(),
                    ledger.snapshot(1002).balance());
        }
    }

    private static void print(String event, Ledger ledger) {
        Snapshot s = ledger.snapshot(1001);
        System.out.printf("%s  余额 %.3f  冻结 %.3f  可用 %.3f  账单 %d%n",
                event, s.balance(), s.frozen(), s.available(), s.bills());
    }
}
