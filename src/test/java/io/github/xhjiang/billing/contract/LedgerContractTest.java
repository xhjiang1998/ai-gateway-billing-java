package io.github.xhjiang.billing.contract;

import io.github.xhjiang.billing.scenario.GatewayScenarios;
import io.github.xhjiang.billing.scenario.LedgerScenarios;
import io.github.xhjiang.billing.scenario.PricingScenarios;
import io.github.xhjiang.billing.support.LedgerFixture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 两种账本逐例验证相同的定价、事务、幂等和网关行为。 */
abstract class LedgerContractTest {
    abstract LedgerFixture fixture();

    @Test
    @DisplayName("首个事件前切换、业务幂等与全部失败释放")
    void failover() throws Exception {
        new GatewayScenarios(fixture()).failover();
    }

    @Test
    @DisplayName("价格、缓存、峰谷时段与倍率")
    void prices() throws Exception {
        new PricingScenarios().prices();
    }

    @Test
    @DisplayName("12 笔并发预扣，3 笔通过，9 笔拒绝")
    void competingCalls() throws Exception {
        new LedgerScenarios(fixture()).competingCalls();
    }

    @Test
    @DisplayName("32 次同 ID 预扣与 32 次结算各生效一次")
    void repeatedDelivery() throws Exception {
        new LedgerScenarios(fixture()).repeatedDelivery();
    }

    @Test
    @DisplayName("应收 0.90，实扣 0.60，保护其他预扣 0.40")
    void overage() throws Exception {
        new LedgerScenarios(fixture()).overage();
    }

    @Test
    @DisplayName("过期释放、迟到结算与在途保护")
    void lateSettlement() throws Exception {
        new LedgerScenarios(fixture()).lateSettlement();
    }

    @Test
    @DisplayName("释放和结算并发时只有一个终态")
    void closeRace() throws Exception {
        new LedgerScenarios(fixture()).closeRace();
    }

    @Test
    @DisplayName("写入账单后故障，整段事务回滚")
    void rollback() throws Exception {
        new LedgerScenarios(fixture()).rollback();
    }

    @Test
    @DisplayName("相同调用 ID 请求冲突、跨账户隔离、不同轮次独立计费")
    void retriesAndIsolation() throws Exception {
        new LedgerScenarios(fixture()).retriesAndIsolation();
    }

    @Test
    @DisplayName("同账户两笔不同请求并发结算不透支")
    void parallelSettlement() throws Exception {
        new LedgerScenarios(fixture()).parallelSettlement();
    }

    @Test
    @DisplayName("流中断时估算计费，禁止重放")
    void streamCut() throws Exception {
        new GatewayScenarios(fixture()).streamCut();
    }

    @Test
    @DisplayName("用量未知时保留冻结，等待核对")
    void unknownFailure() throws Exception {
        new GatewayScenarios(fixture()).unknownFailure();
    }
}
