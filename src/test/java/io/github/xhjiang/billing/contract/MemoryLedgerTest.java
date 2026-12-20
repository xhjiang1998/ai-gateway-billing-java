package io.github.xhjiang.billing.contract;

import io.github.xhjiang.billing.support.LedgerFixture;
import io.github.xhjiang.billing.support.MemoryLedgerFixture;

class MemoryLedgerTest extends LedgerContractTest {
    @Override
    LedgerFixture fixture() {
        return new MemoryLedgerFixture();
    }
}
