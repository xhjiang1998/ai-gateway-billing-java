package io.github.xhjiang.billing.infrastructure.postgres;

import java.sql.SQLException;

/** JDBC 错误在适配器内部保留原始 SQLState，业务端口不依赖 JDBC。 */
public final class LedgerAccessException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    LedgerAccessException(SQLException cause) {
        super("计费数据库操作失败，SQLState=" + cause.getSQLState(), cause);
    }

    boolean isRetryable() {
        String state = ((SQLException) getCause()).getSQLState();
        return "40001".equals(state) || "40P01".equals(state);
    }
}
