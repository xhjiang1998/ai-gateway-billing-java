package io.github.xhjiang.billing.scenario;

import static io.github.xhjiang.billing.support.BillingFixtures.ACTUAL;
import static io.github.xhjiang.billing.support.BillingFixtures.CLOCK;
import static io.github.xhjiang.billing.support.BillingFixtures.EMPTY;
import static io.github.xhjiang.billing.support.BillingFixtures.PLAN;
import static io.github.xhjiang.billing.support.BillingFixtures.TIME;
import static io.github.xhjiang.billing.support.BillingFixtures.sample;
import static io.github.xhjiang.billing.support.Checks.check;
import static io.github.xhjiang.billing.support.Checks.eq;
import static io.github.xhjiang.billing.support.Checks.expect;

import io.github.xhjiang.billing.application.command.SettlementCommand;
import io.github.xhjiang.billing.application.port.Ledger;
import io.github.xhjiang.billing.application.port.ModelProvider;
import io.github.xhjiang.billing.application.port.ProviderAttempt;
import io.github.xhjiang.billing.application.port.ProviderOutcome;
import io.github.xhjiang.billing.application.result.BillingReceipt;
import io.github.xhjiang.billing.application.service.BillingService;
import io.github.xhjiang.billing.application.service.ModelGateway;
import io.github.xhjiang.billing.domain.model.BillingRequest;
import io.github.xhjiang.billing.domain.model.HoldStatus;
import io.github.xhjiang.billing.support.LedgerFixture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public final class GatewayScenarios {
    private final LedgerFixture fixture;
    private final Ledger ledger;
    private final BillingService billing;
    private final ModelGateway gateway;

    public GatewayScenarios(LedgerFixture fixture) {
        this.fixture = fixture;
        ledger = fixture.ledger();
        billing = new BillingService(ledger, CLOCK);
        gateway = new ModelGateway(billing, CLOCK);
    }

    private static final class ForcedFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    public void failover() throws Exception {
        long userId = fixture.open("1");
        AtomicInteger calls = new AtomicInteger();
        List<String> ids = new ArrayList<>();
        ModelProvider limited =
                requestId -> {
                    calls.incrementAndGet();
                    ids.add(requestId);
                    return new ProviderAttempt("p1", ProviderOutcome.RETRY_BEFORE_COMMIT, EMPTY, 0);
                };
        ModelProvider success =
                requestId -> {
                    calls.incrementAndGet();
                    ids.add(requestId);
                    return new ProviderAttempt("p2", ProviderOutcome.COMPLETE, ACTUAL, 120);
                };
        BillingRequest request = sample(userId, "retry");
        BillingReceipt receipt = gateway.execute(request, PLAN, List.of(limited, success));
        check(receipt.attempts() == 2 && ids.get(0).equals(ids.get(1)), "切换未复用内部 ID");
        check(
                gateway.execute(request, PLAN, List.of(success)).replayed() && calls.get() == 2,
                "调用重放");
        BillingReceipt released =
                gateway.execute(sample(userId, "fail"), PLAN, List.of(limited, limited));
        check(released.hold().status() == HoldStatus.RELEASED, "失败未释放");
        check(
                !billing.settle(
                                new SettlementCommand(
                                        userId, released.hold().requestId(), "mock", ACTUAL, TIME))
                        .applied(),
                "释放后重复收费");
        check(ledger.snapshot(userId).bills() == 1, "失败切换账单数");
    }

    public void streamCut() throws Exception {
        long userId = fixture.open("1");
        BillingReceipt receipt =
                gateway.execute(
                        sample(userId, "stream"),
                        PLAN,
                        List.of(
                                requestId ->
                                        new ProviderAttempt(
                                                "p1", ProviderOutcome.INTERRUPTED, EMPTY, 16),
                                requestId -> {
                                    throw new AssertionError("已经输出不能重试");
                                }));
        // ceil(2997/4)=750，ceil(16/4)=4。
        eq(receipt.hold().charged(), "0.0762");
        check(ledger.snapshot(userId).bills() == 1, "断流账单");
    }

    public void unknownFailure() throws Exception {
        long userId = fixture.open("1");
        expect(
                ForcedFailure.class,
                () ->
                        gateway.execute(
                                sample(userId, "unknown"),
                                PLAN,
                                List.of(
                                        requestId -> {
                                            throw new ForcedFailure();
                                        })));
        eq(ledger.snapshot(userId).frozen(), "0.40");
        check(
                gateway.execute(
                                sample(userId, "unknown"),
                                PLAN,
                                List.of(
                                        requestId -> {
                                            throw new AssertionError("未知结果不能自动重新推理");
                                        }))
                        .replayed(),
                "复用原调用");
    }
}
