package io.github.xhjiang.billing.contract;

import io.github.xhjiang.billing.support.LedgerFixture;
import io.github.xhjiang.billing.support.PostgresLedgerFixture;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "BILLING_TEST_URL", matches = ".+")
class PostgresLedgerTest extends LedgerContractTest {
    @Override
    LedgerFixture fixture() {
        return new PostgresLedgerFixture();
    }

    @AfterAll
    static void reconcile() throws Exception {
        PostgresLedgerFixture.reconcile();
    }
}
