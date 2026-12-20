package io.github.xhjiang.billing.support;

import static java.math.BigDecimal.ONE;

import io.github.xhjiang.billing.application.port.Ledger;
import io.github.xhjiang.billing.infrastructure.memory.MemoryLedger;

import java.math.BigDecimal;

public final class MemoryLedgerFixture implements LedgerFixture {
    private final MemoryLedger ledger = new MemoryLedger();
    private long lastUserId;

    @Override
    public Ledger ledger() {
        return ledger;
    }

    @Override
    public long open(String balance) {
        long userId = ++lastUserId;
        ledger.open(userId, new BigDecimal(balance), ONE);
        return userId;
    }
}
