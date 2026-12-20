package io.github.xhjiang.billing.application.port;

@FunctionalInterface
public interface ModelProvider {
    ProviderAttempt call(String requestId);
}
