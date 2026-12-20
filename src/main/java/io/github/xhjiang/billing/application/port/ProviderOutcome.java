package io.github.xhjiang.billing.application.port;

public enum ProviderOutcome {
    RETRY_BEFORE_COMMIT, // 明确无用量的可重试错误，如首个事件之前的 429
    NO_USAGE, // 确认不扣费且不重试
    COMPLETE, // 正常结束
    INTERRUPTED // 已经开始交付，不能回放工具调用
}
