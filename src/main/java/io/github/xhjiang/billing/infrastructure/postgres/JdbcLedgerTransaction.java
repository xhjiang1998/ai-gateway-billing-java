package io.github.xhjiang.billing.infrastructure.postgres;

import io.github.xhjiang.billing.application.port.LedgerTransaction;
import io.github.xhjiang.billing.domain.model.AccountSnapshot;
import io.github.xhjiang.billing.domain.model.BalanceHold;
import io.github.xhjiang.billing.domain.model.BillingAccount;
import io.github.xhjiang.billing.domain.model.BillingRecord;
import io.github.xhjiang.billing.domain.model.BillingRequest;
import io.github.xhjiang.billing.domain.model.HoldStatus;
import io.github.xhjiang.billing.domain.model.Settlement;
import io.github.xhjiang.billing.domain.pricing.PricingPlan;
import io.github.xhjiang.billing.domain.pricing.TokenUsage;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Locale;

/** 创建事务视图时先锁定账户，后续冻结查询和写入共用该连接。 */
final class JdbcLedgerTransaction implements LedgerTransaction {
    private static final String LOCK_ACCOUNT = """
            SELECT balance, total_spent, billing_rate
            FROM t_billing_account
            WHERE user_id = ? FOR UPDATE
            """;

    private static final String INSERT_HOLD = """
            INSERT INTO t_balance_hold (
                request_id, user_id, api_key_id, call_id, model_id, body_hash, body_bytes,
                max_output, amount, status, created_at, input_price, output_price,
                cache_read_price, cache_write_price, peak_enabled, off_peak_input_price,
                off_peak_output_price, group_rate, billing_rate
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'open', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String UPDATE_HOLD = """
            UPDATE t_balance_hold
            SET status = ?, charged = ?, overage = ?, settled_at = ?
            WHERE user_id = ? AND request_id = ? AND status = ?
            """;

    private static final String DEBIT_ACCOUNT = """
            UPDATE t_billing_account
            SET balance = balance - ?, total_spent = total_spent + ?, updated_at = ?
            WHERE user_id = ? AND balance >= ?
            """;

    private static final String INSERT_BILL = """
            INSERT INTO t_billing_record (
                request_id, user_id, api_key_id, model_id, provider_code, input_tokens,
                output_tokens, cache_read_tokens, cache_write_tokens, usage_estimated,
                cost_basis, cost, billing_rate, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String INSERT_OVERAGE = """
            INSERT INTO t_quota_ledger (
                request_id, user_id, kind, amount, balance_after, created_at
            ) VALUES (?, ?, 'overage', ?, ?, ?)
            """;

    private static final String SELECT_TOTALS = """
            SELECT COUNT(*), COALESCE(SUM(cost_basis), 0),
                   (SELECT COALESCE(SUM(amount), 0) FROM t_quota_ledger WHERE user_id = ?)
            FROM t_billing_record WHERE user_id = ?
            """;

    private final Connection connection;
    private final long userId;
    private BillingAccount account;

    JdbcLedgerTransaction(Connection connection, long userId) throws SQLException {
        this.connection = connection;
        this.userId = userId;
        try (PreparedStatement statement = bind(LOCK_ACCOUNT, userId);
                ResultSet row = statement.executeQuery()) {
            if (!row.next()) {
                throw new IllegalArgumentException("账户不存在");
            }
            account =
                    new BillingAccount(
                            userId,
                            row.getBigDecimal(1),
                            row.getBigDecimal(2),
                            row.getBigDecimal(3));
        }
    }

    @Override
    public BillingAccount account() {
        return account;
    }

    @Override
    public BalanceHold findByRequestId(String requestId) {
        return find(
                "SELECT * FROM t_balance_hold WHERE user_id=? AND request_id=? FOR UPDATE",
                requestId);
    }

    @Override
    public BalanceHold findByCallId(String callId) {
        return find(
                "SELECT * FROM t_balance_hold WHERE user_id=? AND call_id=? FOR UPDATE", callId);
    }

    private BalanceHold find(String sql, String identifier) {
        try (PreparedStatement statement = bind(sql, userId, identifier);
                ResultSet row = statement.executeQuery()) {
            if (!row.next()) {
                return null;
            }
            return mapHold(row);
        } catch (SQLException failure) {
            throw new LedgerAccessException(failure);
        }
    }

    private BalanceHold mapHold(ResultSet row) throws SQLException {
        BillingRequest request =
                new BillingRequest(
                        userId,
                        row.getString("api_key_id"),
                        row.getString("call_id"),
                        row.getString("model_id"),
                        row.getString("body_hash"),
                        row.getInt("body_bytes"),
                        row.getInt("max_output"));
        PricingPlan plan =
                new PricingPlan(
                        row.getBigDecimal("input_price"),
                        row.getBigDecimal("output_price"),
                        row.getBigDecimal("cache_read_price"),
                        row.getBigDecimal("cache_write_price"),
                        row.getBoolean("peak_enabled"),
                        row.getBigDecimal("off_peak_input_price"),
                        row.getBigDecimal("off_peak_output_price"),
                        row.getBigDecimal("group_rate"));
        Timestamp end = row.getTimestamp("settled_at");
        return new BalanceHold(
                row.getString("request_id"),
                request,
                plan,
                row.getBigDecimal("billing_rate"),
                row.getBigDecimal("amount"),
                HoldStatus.valueOf(row.getString("status").toUpperCase(Locale.ROOT)),
                row.getBigDecimal("charged"),
                row.getBigDecimal("overage"),
                row.getTimestamp("created_at").toInstant(),
                end == null ? null : end.toInstant());
    }

    @Override
    public BigDecimal sumOpenHoldsExcluding(String except) {
        String sql =
                """
                SELECT COALESCE(SUM(amount), 0)
                FROM t_balance_hold
                WHERE user_id=? AND status='open'
                """;
        try (PreparedStatement statement =
                        except == null
                                ? bind(sql, userId)
                                : bind(sql + " AND request_id<>?", userId, except);
                ResultSet row = statement.executeQuery()) {
            row.next();
            return row.getBigDecimal(1);
        } catch (SQLException failure) {
            throw new LedgerAccessException(failure);
        }
    }

    @Override
    public void insertHold(BalanceHold hold) {
        BillingRequest request = hold.request();
        PricingPlan plan = hold.plan();
        updateOne(
                INSERT_HOLD,
                hold.requestId(),
                userId,
                request.keyId(),
                request.callId(),
                request.modelId(),
                request.bodyHash(),
                request.bodyBytes(),
                request.maxOutput(),
                hold.amount(),
                Timestamp.from(hold.createdAt()),
                plan.inputPrice(),
                plan.outputPrice(),
                plan.cacheReadPrice(),
                plan.cacheWritePrice(),
                plan.peakEnabled(),
                plan.offPeakInputPrice(),
                plan.offPeakOutputPrice(),
                plan.groupRate(),
                hold.rate());
    }

    @Override
    public void updateHold(BalanceHold old, BalanceHold next) {
        updateOne(
                UPDATE_HOLD,
                next.status().name().toLowerCase(Locale.ROOT),
                next.charged(),
                next.overage(),
                Timestamp.from(next.closedAt()),
                userId,
                old.requestId(),
                old.status().name().toLowerCase(Locale.ROOT));
    }

    @Override
    public void recordSettlement(BalanceHold previous, Settlement settlement) {
        BalanceHold hold = settlement.hold();
        BillingRecord bill = settlement.bill();
        Timestamp now = Timestamp.from(hold.closedAt());
        updateOne(DEBIT_ACCOUNT, bill.cost(), bill.cost(), now, userId, bill.cost());
        // 不同账户会共享池记录。按数据库当前值原子累加，避免覆盖其他账户的并发更新。
        updateOne(
                "UPDATE t_pool_account SET consumed=consumed+?, updated_at=? WHERE id=1",
                bill.costBasis(),
                now);
        insertBill(hold, bill, now);
        account = account.debit(bill.cost());
        if (hold.overage().signum() > 0) {
            updateOne(
                    INSERT_OVERAGE,
                    hold.requestId(),
                    userId,
                    hold.overage(),
                    account.balance(),
                    now);
        }
        updateHold(previous, hold);
    }

    private void insertBill(BalanceHold hold, BillingRecord bill, Timestamp now) {
        TokenUsage usage = bill.usage();
        updateOne(
                INSERT_BILL,
                hold.requestId(),
                userId,
                hold.request().keyId(),
                hold.request().modelId(),
                bill.provider(),
                usage.prompt(),
                usage.output(),
                usage.cacheRead(),
                usage.cacheWrite(),
                usage.estimated(),
                bill.costBasis(),
                bill.cost(),
                hold.rate(),
                now);
    }

    @Override
    public AccountSnapshot snapshot() {
        BigDecimal frozen = totalOpenHolds();
        try (PreparedStatement statement = bind(SELECT_TOTALS, userId, userId);
                ResultSet row = statement.executeQuery()) {
            row.next();
            return new AccountSnapshot(
                    account.balance(),
                    frozen,
                    account.spent(),
                    row.getInt(1),
                    row.getBigDecimal(2),
                    row.getBigDecimal(3));
        } catch (SQLException failure) {
            throw new LedgerAccessException(failure);
        }
    }

    private PreparedStatement bind(String sql, Object... params) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < params.length; i++) statement.setObject(i + 1, params[i]);
            return statement;
        } catch (SQLException e) {
            try {
                statement.close();
            } catch (SQLException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    /** 条件更新冲突或缺少额度池都使事务回滚，避免仅账户扣款成功。 */
    private void updateOne(String sql, Object... params) {
        try (PreparedStatement statement = bind(sql, params)) {
            if (statement.executeUpdate() != 1) {
                throw new IllegalStateException("预期恰好写入一行");
            }
        } catch (SQLException failure) {
            throw new LedgerAccessException(failure);
        }
    }
}
