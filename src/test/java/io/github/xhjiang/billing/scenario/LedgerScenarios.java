package io.github.xhjiang.billing.scenario;

import static io.github.xhjiang.billing.support.BillingFixtures.ACTUAL;
import static io.github.xhjiang.billing.support.BillingFixtures.CLOCK;
import static io.github.xhjiang.billing.support.BillingFixtures.PLAN;
import static io.github.xhjiang.billing.support.BillingFixtures.TIME;
import static io.github.xhjiang.billing.support.BillingFixtures.sample;
import static io.github.xhjiang.billing.support.Checks.check;
import static io.github.xhjiang.billing.support.Checks.eq;
import static io.github.xhjiang.billing.support.Checks.expect;
import static io.github.xhjiang.billing.support.ConcurrentCalls.race;

import io.github.xhjiang.billing.application.command.SettlementCommand;
import io.github.xhjiang.billing.application.port.Ledger;
import io.github.xhjiang.billing.application.service.BillingService;
import io.github.xhjiang.billing.domain.exception.IdempotencyConflictException;
import io.github.xhjiang.billing.domain.exception.InsufficientQuotaException;
import io.github.xhjiang.billing.domain.model.AccountSnapshot;
import io.github.xhjiang.billing.domain.model.BalanceHold;
import io.github.xhjiang.billing.domain.model.BillingRequest;
import io.github.xhjiang.billing.domain.model.HoldStatus;
import io.github.xhjiang.billing.domain.model.Settlement;
import io.github.xhjiang.billing.domain.pricing.TokenUsage;
import io.github.xhjiang.billing.support.LedgerFixture;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

public final class LedgerScenarios {
    private final LedgerFixture fixture;
    private final Ledger ledger;
    private final BillingService billing;

    public LedgerScenarios(LedgerFixture fixture) {
        this.fixture = fixture;
        ledger = fixture.ledger();
        billing = new BillingService(ledger, CLOCK);
    }

    private BalanceHold reserve(long user, String callId) {
        return billing.reserve(sample(user, callId), PLAN).hold();
    }

    private static final class ForcedFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    public void competingCalls() throws Exception {
        long userId = fixture.open("1.40");
        int winners =
                race(
                        12,
                        i -> {
                            try {
                                reserve(userId, "request-" + i);
                                return true;
                            } catch (InsufficientQuotaException e) {
                                return false;
                            }
                        });
        check(winners == 3, "12 笔请求中应有 3 笔成功");
        AccountSnapshot snapshot = ledger.snapshot(userId);
        eq(snapshot.balance(), "1.40");
        eq(snapshot.frozen(), "1.20");
        eq(snapshot.available(), "0.20");
        check(snapshot.bills() == 0, "预扣不能生成账单");
    }

    public void repeatedDelivery() throws Exception {
        long userId = fixture.open("1");
        check(race(32, i -> billing.reserve(sample(userId, "same"), PLAN).applied()) == 1, "重复预扣");
        BalanceHold hold = reserve(userId, "same");
        check(
                race(
                                32,
                                i ->
                                        billing.settle(
                                                        new SettlementCommand(
                                                                userId,
                                                                hold.requestId(),
                                                                "mock",
                                                                ACTUAL,
                                                                TIME))
                                                .applied())
                        == 1,
                "重复结算");
        check(!billing.release(userId, hold.requestId()).applied(), "结算后不能释放");
        AccountSnapshot snapshot = ledger.snapshot(userId);
        check(snapshot.bills() == 1, "账单数");
        eq(snapshot.frozen(), "0");
        eq(snapshot.balance(), "0.872");
        eq(snapshot.spent(), "0.128");
        eq(snapshot.basis(), "0.128");
    }

    public void overage() throws Exception {
        long userId = fixture.open("1");
        BalanceHold firstHold = reserve(userId, "a");
        reserve(userId, "b");
        billing.settle(
                new SettlementCommand(
                        userId,
                        firstHold.requestId(),
                        "mock",
                        TokenUsage.chat(6000, 0, 1000),
                        TIME));
        AccountSnapshot snapshot = ledger.snapshot(userId);
        eq(snapshot.frozen(), "0.40");
        eq(snapshot.balance(), "0.40");
        eq(snapshot.spent(), "0.60");
        eq(snapshot.basis(), "0.90");
        eq(snapshot.overage(), "0.30");
    }

    public void lateSettlement() throws Exception {
        long userId = fixture.open("0.4");
        BalanceHold firstHold = reserve(userId, "old");
        check(
                !billing.expire(userId, firstHold.requestId(), TIME.minusSeconds(1)).applied(),
                "过早清理");
        Clock later = Clock.offset(CLOCK, Duration.ofMinutes(11));
        BillingService cleaner = new BillingService(ledger, later);
        check(
                cleaner.expire(userId, firstHold.requestId(), TIME.plusSeconds(60)).applied(),
                "超时未清理");
        reserve(userId, "new");
        check(
                cleaner.settle(
                                new SettlementCommand(
                                        userId, firstHold.requestId(), "mock", ACTUAL, TIME))
                        .applied(),
                "迟到结算未生效");
        AccountSnapshot snapshot = ledger.snapshot(userId);
        eq(snapshot.balance(), "0.40");
        eq(snapshot.frozen(), "0.40");
        eq(snapshot.overage(), "0.128");
    }

    public void closeRace() throws Exception {
        long userId = fixture.open("1");
        String requestId = reserve(userId, "duel").requestId();
        int winners =
                race(
                        2,
                        i ->
                                i == 0
                                        ? billing.release(userId, requestId).applied()
                                        : billing.settle(
                                                        new SettlementCommand(
                                                                userId, requestId, "mock", ACTUAL,
                                                                TIME))
                                                .applied());
        check(winners == 1, "释放和结算都生效");
        BalanceHold hold = reserve(userId, "duel");
        AccountSnapshot snapshot = ledger.snapshot(userId);
        boolean paid = hold.status() == HoldStatus.SETTLED;
        check(
                (paid || hold.status() == HoldStatus.RELEASED)
                        && snapshot.bills() == (paid ? 1 : 0),
                "状态与账单");
        eq(snapshot.balance(), paid ? "0.872" : "1");
        eq(snapshot.frozen(), "0");
    }

    public void rollback() throws Exception {
        long userId = fixture.open("1");
        String requestId = reserve(userId, "rollback").requestId();
        expect(
                ForcedFailure.class,
                () ->
                        ledger.withAccount(
                                userId,
                                tx -> {
                                    BalanceHold old = tx.findByRequestId(requestId);
                                    Settlement settlement =
                                            old.settle(
                                                    "mock",
                                                    TokenUsage.chat(20000, 0, 0),
                                                    TIME,
                                                    tx.account(),
                                                    tx.sumOpenHoldsExcluding(requestId),
                                                    TIME);
                                    tx.recordSettlement(old, settlement);
                                    throw new ForcedFailure();
                                }));
        AccountSnapshot snapshot = ledger.snapshot(userId);
        eq(snapshot.frozen(), "0.4");
        eq(snapshot.balance(), "1");
        eq(snapshot.basis(), "0");
        eq(snapshot.overage(), "0");
        check(snapshot.bills() == 0, "未回滚账单");
        check(
                billing.settle(new SettlementCommand(userId, requestId, "mock", ACTUAL, TIME))
                        .applied(),
                "未能重新结算");
    }

    public void retriesAndIsolation() throws Exception {
        long userId = fixture.open("1"), other = fixture.open("1");
        BalanceHold firstHold = reserve(userId, "same");
        BillingRequest changed =
                BillingRequest.fromBody(userId, "key001", "same", "chat-demo", "other", 1000);
        expect(IdempotencyConflictException.class, () -> billing.reserve(changed, PLAN));
        expect(IllegalArgumentException.class, () -> billing.release(other, firstHold.requestId()));
        check(!reserve(other, "same").requestId().equals(firstHold.requestId()), "跨用户互相影响");
        billing.settle(new SettlementCommand(userId, firstHold.requestId(), "p", ACTUAL, TIME));
        billing.settle(
                new SettlementCommand(
                        userId, reserve(userId, "new").requestId(), "p", ACTUAL, TIME));
        eq(ledger.snapshot(userId).balance(), "0.744");
    }

    public void parallelSettlement() throws Exception {
        long userId = fixture.open("0.8");
        List<BalanceHold> holds = List.of(reserve(userId, "a"), reserve(userId, "b"));
        check(
                race(
                                2,
                                i ->
                                        billing.settle(
                                                        new SettlementCommand(
                                                                userId,
                                                                holds.get(i).requestId(),
                                                                "p",
                                                                TokenUsage.chat(6000, 0, 1000),
                                                                TIME))
                                                .applied())
                        == 2,
                "两笔应分别结算");
        AccountSnapshot snapshot = ledger.snapshot(userId);
        eq(snapshot.balance(), "0");
        eq(snapshot.spent(), "0.8");
        eq(snapshot.overage(), "1.0");
        eq(snapshot.basis(), "1.8");
    }
}
