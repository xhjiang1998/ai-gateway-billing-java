package io.github.xhjiang.billing.domain.exception;

public final class InsufficientQuotaException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public InsufficientQuotaException() {
        super("账户可用余额不足");
    }
}
