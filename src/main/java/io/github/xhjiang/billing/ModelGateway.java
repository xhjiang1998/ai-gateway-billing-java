package io.github.xhjiang.billing;

import java.time.Clock;
import java.util.List;
import java.util.Objects;

import static io.github.xhjiang.billing.Ledger.*;
import static io.github.xhjiang.billing.Pricing.*;

/**
 * 计费与模型调用的边界。入参已通过鉴权、限流、权限检查和输出上限裁剪。
 * Provider 适配器将 JSON / SSE 解码为统一用量。网关不持久化提示词或响应正文。
 */
public final class ModelGateway {
    public enum Outcome {
        RETRY_BEFORE_COMMIT, // 明确无用量的可重试错误，如首个事件之前的 429
        NO_USAGE,            // 确认不扣费且不重试
        COMPLETE,            // 正常结束
        INTERRUPTED          // 已经开始交付，不能回放工具调用
    }

    public record Attempt(String provider, Outcome outcome, Usage usage, long emittedBytes) {
        public Attempt {
            if (provider.isBlank() || emittedBytes < 0) throw new IllegalArgumentException();
            Objects.requireNonNull(outcome);
            Objects.requireNonNull(usage);
            if ((outcome == Outcome.RETRY_BEFORE_COMMIT || outcome == Outcome.NO_USAGE)
                    && (emittedBytes != 0 || usage.total() != 0)) {
                throw new IllegalArgumentException("已有输出或用量，禁止重试或免费释放");
            }
        }
    }

    @FunctionalInterface
    public interface Provider {
        Attempt call(String requestId);
    }

    /** 只返回计费回执。重放同一 callId 时不再执行上游，业务响应的缓存由调用方负责。 */
    public record Receipt(Hold hold, boolean replayed, int attempts) {}

    private final BillingService billing;
    private final Clock clock;

    public ModelGateway(BillingService billing, Clock clock) {
        this.billing = billing;
        this.clock = clock;
    }

    public Receipt execute(Request request, Plan plan, List<Provider> candidates) {
        List<Provider> providers = List.copyOf(candidates);
        if (providers.isEmpty()) throw new IllegalArgumentException("没有可用的上游");
        BillingService.Change reservation = billing.reserve(request, plan);
        if (!reservation.applied()) return new Receipt(reservation.hold(), true, 0);

        String id = reservation.hold().requestId();
        int tries = 0;
        for (Provider provider : providers) {
            tries++;
            // 调用在事务外执行。无法确认用量的异常向上传播，禁止在 finally 中无条件释放。
            Attempt attempt = provider.call(id);
            if (attempt.outcome() == Outcome.RETRY_BEFORE_COMMIT) continue;
            if (attempt.outcome() == Outcome.NO_USAGE) break;

            Usage usage = attempt.usage().finish(request.bodyBytes(), attempt.emittedBytes(),
                    attempt.outcome() == Outcome.COMPLETE);
            BillingService.Change result = billing.settle(request.userId(), id,
                    attempt.provider(), usage, clock.instant());
            if (result.hold().status() != Status.SETTLED) {
                throw new IllegalStateException("已产生用量但预扣已释放，需要核对 " + id);
            }
            return new Receipt(result.hold(), false, tries);
        }
        Hold released = billing.release(request.userId(), id).hold();
        return new Receipt(released, false, tries);
    }
}
