package io.github.xhjiang.billing.infrastructure.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

class PostgresLedgerRetryTest {
    @Test
    void retriesDeadlocksAndSerializationFailuresUpToEightAttempts() {
        for (String state : List.of("40001", "40P01")) {
            assertAttempts(state, 8);
        }
    }

    @Test
    void doesNotRetryConnectionFailureOrConstraintViolation() {
        for (String state : List.of("08006", "23505")) {
            assertAttempts(state, 1);
        }
    }

    private void assertAttempts(String state, int expected) {
        AtomicInteger attempts = new AtomicInteger();
        PostgresLedger ledger =
                new PostgresLedger(
                        () -> {
                            attempts.incrementAndGet();
                            throw new SQLException("模拟数据库故障", state);
                        });

        LedgerAccessException failure =
                assertThrows(LedgerAccessException.class, () -> ledger.snapshot(1));
        assertEquals(state, ((SQLException) failure.getCause()).getSQLState());
        assertEquals(expected, attempts.get());
    }
}
