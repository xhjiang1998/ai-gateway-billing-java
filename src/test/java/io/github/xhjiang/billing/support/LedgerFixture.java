package io.github.xhjiang.billing.support;

import io.github.xhjiang.billing.application.port.Ledger;

import java.sql.SQLException;

public interface LedgerFixture {
    Ledger ledger();

    long open(String balance) throws SQLException;
}
