package io.github.xhjiang.billing.domain.exception;

public final class IdempotencyConflictException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public IdempotencyConflictException() {
        super("同一个 callId 已用于不同请求");
    }
}
