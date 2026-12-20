package io.github.xhjiang.billing.support;

import io.github.xhjiang.billing.application.port.Ledger;
import io.github.xhjiang.billing.infrastructure.postgres.PostgresLedger;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

public final class PostgresLedgerFixture implements LedgerFixture {
    private static final AtomicLong NEXT_USER_ID =
            new AtomicLong(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L));
    private final Ledger ledger = new PostgresLedger(PostgresLedgerFixture::connection);

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(
                System.getenv("BILLING_TEST_URL"),
                System.getenv("BILLING_TEST_USER"),
                System.getenv("BILLING_TEST_PASSWORD"));
    }

    @Override
    public Ledger ledger() {
        return ledger;
    }

    @Override
    public long open(String balance) throws SQLException {
        long userId = NEXT_USER_ID.incrementAndGet();
        try (Connection connection = connection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "INSERT INTO t_billing_account(user_id,balance) VALUES (?,?)")) {
            statement.setLong(1, userId);
            statement.setBigDecimal(2, new BigDecimal(balance));
            statement.executeUpdate();
        }
        return userId;
    }

    public static void reconcile() throws Exception {
        try (Connection connection = connection();
                Statement statement = connection.createStatement()) {
            String sql = Files.readString(Path.of("db/reconcile.sql"));
            for (String query : sql.split(";")) {
                if (query.isBlank()) {
                    continue;
                }
                try (ResultSet rows = statement.executeQuery(query)) {
                    Checks.check(!rows.next(), "对账失败 " + query);
                }
            }
        }
        System.out.println("PostgreSQL 全库对账通过");
    }
}
