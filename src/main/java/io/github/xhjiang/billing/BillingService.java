package io.github.xhjiang.billing;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import static io.github.xhjiang.billing.Ledger.*;
import static io.github.xhjiang.billing.Pricing.*;
import static java.math.BigDecimal.ZERO;

/** 所有写操作遵循同一锁顺序。网络请求永远在两个 withAccount 调用之间执行。 */
public final class BillingService {
    public record Change(Hold hold, boolean applied) {}

    public static final class InsufficientQuota extends RuntimeException {
        private static final long serialVersionUID = 1L;
        InsufficientQuota() { super("账户可用余额不足"); }
    }

    public static final class IdempotencyConflict extends RuntimeException {
        private static final long serialVersionUID = 1L;
        IdempotencyConflict() { super("同一个 callId 已用于不同请求"); }
    }

    private final Ledger ledger;
    private final Clock clock;

    public BillingService(Ledger ledger, Clock clock) {
        this.ledger = Objects.requireNonNull(ledger);
        this.clock = Objects.requireNonNull(clock);
    }

    /** 稳定的 callId 用于处理客户端重发。网关内部另生成一个 requestId 关联结算。 */
    public Change reserve(Request req, Plan plan) {
        String id = UUID.randomUUID().toString();
        return ledger.withAccount(req.userId(), tx -> {
            Hold existing = tx.byCall(req.callId());
            if (existing != null) {
                if (!existing.request().equals(req)) throw new IdempotencyConflict();
                return new Change(existing, false);
            }

            Account account = tx.account();
            BigDecimal amount = plan.estimate(req.bodyBytes(), req.maxOutput(), account.rate());
            BigDecimal available = account.balance().subtract(tx.openExcept(null));
            if (available.compareTo(amount) < 0) throw new InsufficientQuota();

            Hold hold = new Hold(id, req, plan, account.rate(), amount,
                    Status.OPEN, ZERO, ZERO, clock.instant(), null);
            tx.insert(hold);  // balance 在预扣阶段保持不变
            return new Change(hold, true);
        });
    }

    /** 结算按原始预扣中的价格快照和完成时间计费。重试时应复用同一份用量及完成时间。 */
    public Change settle(long userId, String id, String provider, Usage usage, Instant completedAt) {
        if (usage.total() == 0) throw new IllegalArgumentException("无用量请确认后释放");
        return ledger.withAccount(userId, tx -> {
            Hold h = requireHold(tx.byRequest(id));  // 拿到用户锁之后只读一次冻结状态
            if (h.status() == Status.SETTLED || h.status() == Status.RELEASED) return new Change(h, false);

            BigDecimal basis = h.plan().basis(usage, completedAt);
            BigDecimal target = h.plan().target(basis, h.rate());
            BigDecimal spendable = tx.account().balance().subtract(tx.openExcept(id)).max(ZERO);
            BigDecimal charged = target.min(spendable);
            Hold settled = h.close(Status.SETTLED, charged, target.subtract(charged), clock.instant());

            // 所有写入同生共死。若最后的条件更新影响行数不是 1，则回滚整笔操作。
            tx.post(settled, new Bill(provider, usage, basis, charged));
            tx.change(h, settled);
            return new Change(settled, true);
        });
    }

    /** 只有上游明确没有产生用量时才释放。未知结果留给补账或人工核对。 */
    public Change release(long userId, String id) {
        return ledger.withAccount(userId, tx -> {
            Hold h = requireHold(tx.byRequest(id));
            if (h.status() == Status.SETTLED || h.status() == Status.RELEASED) return new Change(h, false);
            Hold released = h.close(Status.RELEASED, ZERO, ZERO, clock.instant());
            tx.change(h, released);
            return new Change(released, true);
        });
    }

    /** 由外部任务选出候选记录，确认没有活跃租约后调用。锁内再次检查时间和状态。 */
    public Change expire(long userId, String id, Instant cutoff) {
        if (cutoff.isAfter(clock.instant())) throw new IllegalArgumentException("过期边界不能晚于当前时间");
        return ledger.withAccount(userId, tx -> {
            Hold h = requireHold(tx.byRequest(id));
            if (h.status() != Status.OPEN || !h.createdAt().isBefore(cutoff)) return new Change(h, false);
            Hold expired = h.close(Status.EXPIRED, ZERO, ZERO, clock.instant());
            tx.change(h, expired);
            return new Change(expired, true);
        });
    }

    private static Hold requireHold(Hold hold) {
        if (hold == null) throw new IllegalArgumentException("该账户下找不到预扣");
        return hold;
    }
}
