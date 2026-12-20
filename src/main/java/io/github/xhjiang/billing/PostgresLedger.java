package io.github.xhjiang.billing;

import java.math.BigDecimal;
import java.sql.*;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static io.github.xhjiang.billing.Pricing.*;

/** PostgreSQL 账本。每次事务使用独立连接，也可通过连接池的 DataSource::getConnection 注入。 */
public final class PostgresLedger implements Ledger {
    @FunctionalInterface
    public interface Connections { Connection open() throws SQLException; }

    private final Connections connections;

    public PostgresLedger(Connections connections) { this.connections = connections; }

    @Override public <T> T withAccount(long uid, Work<T> work) {
        for (int attempt = 1; ; attempt++) {
            try (Connection c = connections.open()) {
                c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                c.setAutoCommit(false);
                try {
                    // JdbcTx 构造时先锁用户。work 内不得包含模型调用等外部副作用。
                    T result = work.apply(new JdbcTx(c, uid));
                    c.commit();
                    return result;
                } catch (SQLException | RuntimeException | Error failure) {
                    try { c.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                    throw failure;
                }
            } catch (SQLException ex) {
                // 只重试已知回滚的事务。网络断开造成的提交结果未知应按原 ID 查询。
                String state = ex.getSQLState();
                if (attempt >= 8 || !("40001".equals(state) || "40P01".equals(state))) {
                    throw new IllegalStateException("计费数据库操作失败，SQLState=" + state, ex);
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

    private static final class JdbcTx implements Tx {
        private final Connection c;
        private final long uid;
        private Account account;

        JdbcTx(Connection c, long uid) throws SQLException {
            this.c = c;
            this.uid = uid;
            try (PreparedStatement ps = bind("""
                    SELECT balance, total_spent, billing_rate
                    FROM t_billing_account WHERE user_id=? FOR UPDATE
                    """, uid); ResultSet r = ps.executeQuery()) {
                if (!r.next()) throw new IllegalArgumentException("账户不存在");
                account = new Account(r.getBigDecimal(1), r.getBigDecimal(2), r.getBigDecimal(3));
            }
        }

        @Override public Account account() { return account; }

        @Override public Hold byRequest(String id) throws SQLException {
            return find("SELECT * FROM t_balance_hold WHERE user_id=? AND request_id=? FOR UPDATE", id);
        }

        @Override public Hold byCall(String id) throws SQLException {
            return find("SELECT * FROM t_balance_hold WHERE user_id=? AND call_id=? FOR UPDATE", id);
        }

        private Hold find(String sql, String id) throws SQLException {
            try (PreparedStatement ps = bind(sql, uid, id); ResultSet r = ps.executeQuery()) {
                if (!r.next()) return null;
                Request req = new Request(uid, r.getString("api_key_id"), r.getString("call_id"),
                        r.getString("model_id"), r.getString("body_hash"),
                        r.getInt("body_bytes"), r.getInt("max_output"));
                Plan plan = new Plan(r.getBigDecimal("input_price"), r.getBigDecimal("output_price"),
                        r.getBigDecimal("cache_read_price"), r.getBigDecimal("cache_write_price"),
                        r.getBoolean("peak_enabled"), r.getBigDecimal("off_peak_input_price"),
                        r.getBigDecimal("off_peak_output_price"), r.getBigDecimal("group_rate"));
                Timestamp end = r.getTimestamp("settled_at");
                return new Hold(r.getString("request_id"), req, plan, r.getBigDecimal("billing_rate"),
                        r.getBigDecimal("amount"), Status.valueOf(r.getString("status").toUpperCase(Locale.ROOT)),
                        r.getBigDecimal("charged"), r.getBigDecimal("overage"),
                        r.getTimestamp("created_at").toInstant(), end == null ? null : end.toInstant());
            }
        }

        @Override public BigDecimal openExcept(String except) throws SQLException {
            String sql = "SELECT COALESCE(SUM(amount),0) FROM t_balance_hold WHERE user_id=? AND status='open'";
            try (PreparedStatement ps = except == null ? bind(sql, uid) : bind(sql + " AND request_id<>?", uid, except);
                 ResultSet r = ps.executeQuery()) {
                r.next();
                return r.getBigDecimal(1);
            }
        }

        @Override public void insert(Hold h) throws SQLException {
            Request q = h.request();
            Plan p = h.plan();
            updateOne("""
                    INSERT INTO t_balance_hold
                    (request_id,user_id,api_key_id,call_id,model_id,body_hash,body_bytes,max_output,
                     amount,status,created_at,input_price,output_price,cache_read_price,cache_write_price,
                     peak_enabled,off_peak_input_price,off_peak_output_price,group_rate,billing_rate)
                    VALUES (?,?,?,?,?,?,?,?,?,'open',?,?,?,?,?,?,?,?,?,?)
                    """, h.requestId(), uid, q.keyId(), q.callId(), q.modelId(), q.bodyHash(), q.bodyBytes(),
                    q.maxOutput(), h.amount(), Timestamp.from(h.createdAt()), p.input(), p.output(), p.read(),
                    p.write(), p.peakEnabled(), p.offInput(), p.offOutput(), p.groupRate(), h.rate());
        }

        @Override public void change(Hold old, Hold next) throws SQLException {
            updateOne("""
                    UPDATE t_balance_hold SET status=?, charged=?, overage=?, settled_at=?
                    WHERE user_id=? AND request_id=? AND status=?
                    """, next.status().name().toLowerCase(Locale.ROOT), next.charged(), next.overage(),
                    Timestamp.from(next.closedAt()), uid, old.requestId(), old.status().name().toLowerCase(Locale.ROOT));
        }

        @Override public void post(Hold h, Bill b) throws SQLException {
            Timestamp now = Timestamp.from(h.closedAt());
            updateOne("""
                    UPDATE t_billing_account SET balance=balance-?, total_spent=total_spent+?, updated_at=?
                    WHERE user_id=? AND balance>=?
                    """, b.cost(), b.cost(), now, uid, b.cost());
            // 不同账户会共享池记录。按数据库当前值原子累加，避免覆盖其他账户的并发更新。
            updateOne("UPDATE t_pool_account SET consumed=consumed+?, updated_at=? WHERE id=1",
                    b.costBasis(), now);
            Usage u = b.usage();
            updateOne("""
                    INSERT INTO t_billing_record
                    (request_id,user_id,api_key_id,model_id,provider_code,input_tokens,output_tokens,
                     cache_read_tokens,cache_write_tokens,usage_estimated,cost_basis,cost,billing_rate,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, h.requestId(), uid, h.request().keyId(), h.request().modelId(), b.provider(),
                    u.prompt(), u.output(), u.cacheRead(), u.cacheWrite(), u.estimated(), b.costBasis(),
                    b.cost(), h.rate(), now);
            account = new Account(account.balance().subtract(b.cost()), account.spent().add(b.cost()), account.rate());
            if (h.overage().signum() > 0) {
                updateOne("""
                        INSERT INTO t_quota_ledger (request_id,user_id,kind,amount,balance_after,created_at)
                        VALUES (?,?,'overage',?,?,?)
                        """, h.requestId(), uid, h.overage(), account.balance(), now);
            }
        }

        @Override public Snapshot snapshot() throws SQLException {
            BigDecimal frozen = openExcept(null);
            try (PreparedStatement ps = bind("""
                    SELECT COUNT(*), COALESCE(SUM(cost_basis),0),
                           (SELECT COALESCE(SUM(amount),0) FROM t_quota_ledger WHERE user_id=?)
                    FROM t_billing_record WHERE user_id=?
                    """, uid, uid); ResultSet r = ps.executeQuery()) {
                r.next();
                return new Snapshot(account.balance(), frozen, account.spent(),
                        r.getInt(1), r.getBigDecimal(2), r.getBigDecimal(3));
            }
        }

        private PreparedStatement bind(String sql, Object... params) throws SQLException {
            PreparedStatement ps = c.prepareStatement(sql);
            try {
                for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
                return ps;
            } catch (SQLException e) {
                ps.close();
                throw e;
            }
        }

        /** 条件更新冲突或缺少额度池都使事务回滚，避免仅账户扣款成功。 */
        private void updateOne(String sql, Object... params) throws SQLException {
            try (PreparedStatement ps = bind(sql, params)) {
                if (ps.executeUpdate() != 1) throw new IllegalStateException("预期恰好写入一行");
            }
        }
    }
}
