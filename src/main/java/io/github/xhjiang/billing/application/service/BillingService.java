package io.github.xhjiang.billing.application.service;

import io.github.xhjiang.billing.application.command.SettlementCommand;
import io.github.xhjiang.billing.application.port.Ledger;
import io.github.xhjiang.billing.application.port.LedgerTransaction;
import io.github.xhjiang.billing.application.result.BillingOperationResult;
import io.github.xhjiang.billing.domain.model.BalanceHold;
import io.github.xhjiang.billing.domain.model.BillingRequest;
import io.github.xhjiang.billing.domain.model.Settlement;
import io.github.xhjiang.billing.domain.pricing.PricingPlan;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** 一个写用例对应一个账户短事务。领域对象决定金额和状态，服务负责加载与提交。 */
public final class BillingService {
    private final Ledger ledger;
    private final Clock clock;

    public BillingService(Ledger ledger, Clock clock) {
        this.ledger = Objects.requireNonNull(ledger);
        this.clock = Objects.requireNonNull(clock);
    }

    public BillingOperationResult reserve(BillingRequest request, PricingPlan plan) {
        String requestId = UUID.randomUUID().toString();
        return ledger.withAccount(
                request.userId(),
                tx -> {
                    BalanceHold existing = tx.findByCallId(request.callId());
                    if (existing != null) {
                        existing.verifyReplay(request);
                        return new BillingOperationResult(existing, false);
                    }
                    BigDecimal frozen = tx.totalOpenHolds();
                    BalanceHold hold =
                            tx.account().reserve(requestId, request, plan, frozen, clock.instant());
                    tx.insertHold(hold);
                    return new BillingOperationResult(hold, true);
                });
    }

    public BillingOperationResult settle(SettlementCommand command) {
        return ledger.withAccount(
                command.userId(),
                tx -> {
                    BalanceHold hold = requireHold(tx, command.requestId());
                    if (hold.isFinalized()) {
                        return new BillingOperationResult(hold, false);
                    }
                    BigDecimal otherHolds = tx.sumOpenHoldsExcluding(hold.requestId());
                    Settlement settlement =
                            hold.settle(
                                    command.provider(),
                                    command.usage(),
                                    command.completedAt(),
                                    tx.account(),
                                    otherHolds,
                                    clock.instant());
                    tx.recordSettlement(hold, settlement);
                    return new BillingOperationResult(settlement.hold(), true);
                });
    }

    /** 仅在确认无用量时释放。未知结果保留冻结，等待核对。 */
    public BillingOperationResult release(long userId, String requestId) {
        return updateHold(userId, requestId, hold -> hold.release(clock.instant()));
    }

    /** 外部任务确认无活跃租约后调用，锁内再校验时间和状态。 */
    public BillingOperationResult expire(long userId, String requestId, Instant cutoff) {
        return updateHold(userId, requestId, hold -> hold.expire(cutoff, clock.instant()));
    }

    private BillingOperationResult updateHold(
            long userId, String requestId, UnaryOperator<BalanceHold> transition) {
        return ledger.withAccount(
                userId,
                tx -> {
                    BalanceHold previous = requireHold(tx, requestId);
                    BalanceHold next = transition.apply(previous);
                    boolean changed = !previous.equals(next);
                    if (changed) {
                        tx.updateHold(previous, next);
                    }
                    return new BillingOperationResult(next, changed);
                });
    }

    private BalanceHold requireHold(LedgerTransaction tx, String requestId) {
        BalanceHold hold = tx.findByRequestId(requestId);
        if (hold == null) {
            throw new IllegalArgumentException("该账户下找不到预扣");
        }
        return hold;
    }
}
