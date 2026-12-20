package io.github.xhjiang.billing.infrastructure.postgres;

import io.github.xhjiang.billing.application.port.Ledger;
import io.github.xhjiang.billing.application.port.LedgerTransaction;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

/** 每次账户操作使用独立连接。可注入 dataSource::getConnection。 */
public final class PostgresLedger implements Ledger {
    private static final int MAX_ATTEMPTS = 8;

    @FunctionalInterface
    public interface Connections {
        Connection open() throws SQLException;
    }

    private final Connections connections;

    public PostgresLedger(Connections connections) {
        this.connections = Objects.requireNonNull(connections);
    }

    @Override
    public <T> T withAccount(long userId, Function<LedgerTransaction, T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return executeOnce(userId, work);
            } catch (LedgerAccessException failure) {
                // 只重试已明确回滚的序列化失败和死锁。提交结果未知时按原 ID 核对。
                if (attempt >= MAX_ATTEMPTS || !failure.isRetryable()) {
                    throw failure;
                }
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(5L, 10L * attempt + 1));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("事务重试被中断", interrupted);
                }
            }
        }
    }

    private <T> T executeOnce(long userId, Function<LedgerTransaction, T> work) {
        try (Connection connection = connections.open()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            connection.setAutoCommit(false);
            try {
                T result = work.apply(new JdbcLedgerTransaction(connection, userId));
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new LedgerAccessException(failure);
        }
    }
}
