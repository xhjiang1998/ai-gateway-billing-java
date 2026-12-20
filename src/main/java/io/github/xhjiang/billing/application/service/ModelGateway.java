package io.github.xhjiang.billing.application.service;

import io.github.xhjiang.billing.application.command.SettlementCommand;
import io.github.xhjiang.billing.application.port.ModelProvider;
import io.github.xhjiang.billing.application.port.ProviderAttempt;
import io.github.xhjiang.billing.application.port.ProviderOutcome;
import io.github.xhjiang.billing.application.result.BillingOperationResult;
import io.github.xhjiang.billing.application.result.BillingReceipt;
import io.github.xhjiang.billing.domain.model.BalanceHold;
import io.github.xhjiang.billing.domain.model.BillingRequest;
import io.github.xhjiang.billing.domain.model.HoldStatus;
import io.github.xhjiang.billing.domain.pricing.PricingPlan;
import io.github.xhjiang.billing.domain.pricing.TokenUsage;

import java.time.Clock;
import java.util.List;
import java.util.Objects;

/** 计费与模型调用的边界。入参已通过鉴权、限流、权限检查和输出上限裁剪。 ModelProvider 适配器将 JSON / SSE 解码为统一用量。网关不持久化提示词或响应正文。 */
public final class ModelGateway {
    private final BillingService billing;
    private final Clock clock;

    public ModelGateway(BillingService billing, Clock clock) {
        this.billing = Objects.requireNonNull(billing);
        this.clock = Objects.requireNonNull(clock);
    }

    public BillingReceipt execute(
            BillingRequest request, PricingPlan plan, List<ModelProvider> candidates) {
        List<ModelProvider> providers = List.copyOf(candidates);
        if (providers.isEmpty()) {
            throw new IllegalArgumentException("没有可用的上游");
        }
        BillingOperationResult reservation = billing.reserve(request, plan);
        if (!reservation.applied()) {
            return new BillingReceipt(reservation.hold(), true, 0);
        }

        String requestId = reservation.hold().requestId();
        int tries = 0;
        for (ModelProvider provider : providers) {
            tries++;
            // 调用在事务外执行。无法确认用量的异常向上传播，禁止在 finally 中无条件释放。
            ProviderAttempt attempt = provider.call(requestId);
            if (attempt.outcome() == ProviderOutcome.RETRY_BEFORE_COMMIT) {
                continue;
            }
            if (attempt.outcome() == ProviderOutcome.NO_USAGE) {
                break;
            }

            TokenUsage usage =
                    attempt.usage()
                            .finish(
                                    request.bodyBytes(),
                                    attempt.emittedBytes(),
                                    attempt.outcome() == ProviderOutcome.COMPLETE);
            BillingOperationResult result =
                    billing.settle(
                            new SettlementCommand(
                                    request.userId(),
                                    requestId,
                                    attempt.provider(),
                                    usage,
                                    clock.instant()));
            if (result.hold().status() != HoldStatus.SETTLED) {
                throw new IllegalStateException("已产生用量但预扣已释放，需要核对 " + requestId);
            }
            return new BillingReceipt(result.hold(), false, tries);
        }
        BalanceHold released = billing.release(request.userId(), requestId).hold();
        return new BillingReceipt(released, false, tries);
    }
}
