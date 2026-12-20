package io.github.xhjiang.billing.scenario;

import io.github.xhjiang.billing.support.LedgerFixture;
import io.github.xhjiang.billing.support.MemoryLedgerFixture;
import io.github.xhjiang.billing.support.PostgresLedgerFixture;

/** 无需 Maven 的 JDK 入口，与 JUnit 契约测试共用场景。 */
public final class BillingChecks {
    public static void main(String[] args) throws Exception {
        run(new MemoryLedgerFixture());
        if (System.getenv("BILLING_TEST_URL") != null) {
            run(new PostgresLedgerFixture());
            PostgresLedgerFixture.reconcile();
        }
    }

    private static void run(LedgerFixture fixture) throws Exception {
        System.out.println("开始验证 " + fixture.ledger().getClass().getSimpleName());
        LedgerScenarios ledger = new LedgerScenarios(fixture);
        GatewayScenarios gateway = new GatewayScenarios(fixture);
        PricingScenarios pricing = new PricingScenarios();
        int passed = 0;
        pricing.prices();
        System.out.println("PASS " + (++passed) + "  价格、缓存、峰谷时段与倍率");
        ledger.competingCalls();
        System.out.println("PASS " + (++passed) + "  12 笔并发预扣，3 笔通过，9 笔拒绝");
        ledger.repeatedDelivery();
        System.out.println("PASS " + (++passed) + "  32 次同 ID 预扣与 32 次结算各生效一次");
        ledger.overage();
        System.out.println("PASS " + (++passed) + "  应收 0.90，实扣 0.60，保护其他预扣 0.40");
        ledger.lateSettlement();
        System.out.println("PASS " + (++passed) + "  过期释放、迟到结算与在途保护");
        ledger.closeRace();
        System.out.println("PASS " + (++passed) + "  释放和结算并发时只有一个终态");
        ledger.rollback();
        System.out.println("PASS " + (++passed) + "  写入账单后故障，整段事务回滚");
        gateway.failover();
        System.out.println("PASS " + (++passed) + "  首个事件前切换、业务幂等与全部失败释放");
        ledger.retriesAndIsolation();
        System.out.println("PASS " + (++passed) + "  相同调用 ID 请求冲突、跨账户隔离、不同轮次独立计费");
        ledger.parallelSettlement();
        System.out.println("PASS " + (++passed) + "  同账户两笔不同请求并发结算不透支");
        gateway.streamCut();
        System.out.println("PASS " + (++passed) + "  流中断时估算计费，禁止重放");
        gateway.unknownFailure();
        System.out.println("PASS " + (++passed) + "  用量未知时保留冻结，等待核对");
        System.out.println("全部通过，共 " + passed + " 组");
    }
}
