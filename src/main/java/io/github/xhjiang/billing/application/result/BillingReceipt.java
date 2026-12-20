package io.github.xhjiang.billing.application.result;

import io.github.xhjiang.billing.domain.model.BalanceHold;

/** 只返回计费回执。重放同一 callId 时不再执行上游，业务响应的缓存由调用方负责。 */
public record BillingReceipt(BalanceHold hold, boolean replayed, int attempts) {}
