package io.github.xhjiang.billing.application.result;

import io.github.xhjiang.billing.domain.model.BalanceHold;

/** applied 为 false 时，hold 是原始记录，调用方可据其状态判断处理进度。 */
public record BillingOperationResult(BalanceHold hold, boolean applied) {}
