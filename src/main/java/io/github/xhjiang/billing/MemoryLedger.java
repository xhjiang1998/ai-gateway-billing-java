package io.github.xhjiang.billing;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static java.math.BigDecimal.ZERO;

/** 每个用户一把进程内锁。仅用于学习和单进程测试，重启丢失数据。 */
public final class MemoryLedger implements Ledger {
    private static final class Row {
        State state;
        Row(Account account) { state = new State(account); }
    }

    private final Map<Long, Row> users = new ConcurrentHashMap<>();

    public void open(long user, BigDecimal balance, BigDecimal rate) {
        if (users.putIfAbsent(user, new Row(new Account(balance, ZERO, rate))) != null) {
            throw new IllegalArgumentException("用户已经存在");
        }
    }

    @Override public <T> T withAccount(long userId, Work<T> work) {
        Row row = users.get(userId);
        if (row == null) throw new IllegalArgumentException("账户不存在");
        synchronized (row) {
            // 只操作副本。异常时丢弃副本，模拟数据库回滚。
            State draft = new State(row.state);
            try {
                T result = work.apply(draft);
                row.state = draft;
                return result;
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class State implements Tx {
        private Account account;
        private final Map<String, Hold> holds = new HashMap<>();
        private final Map<String, String> calls = new HashMap<>();
        private final Map<String, Bill> bills = new HashMap<>();
        private BigDecimal basis = ZERO;
        private BigDecimal overage = ZERO;

        State(Account account) { this.account = account; }

        State(State old) {
            this(old.account);
            holds.putAll(old.holds);
            calls.putAll(old.calls);
            bills.putAll(old.bills);
            basis = old.basis;
            overage = old.overage;
        }

        @Override public Account account() { return account; }
        @Override public Hold byRequest(String id) { return holds.get(id); }
        @Override public Hold byCall(String callId) { return holds.get(calls.get(callId)); }

        @Override public BigDecimal openExcept(String exceptId) {
            return holds.values().stream()
                    .filter(h -> h.status() == Status.OPEN && !h.requestId().equals(exceptId))
                    .map(Hold::amount).reduce(ZERO, BigDecimal::add);
        }

        @Override public void insert(Hold h) {
            if (holds.putIfAbsent(h.requestId(), h) != null
                    || calls.putIfAbsent(h.request().callId(), h.requestId()) != null) {
                throw new IllegalStateException("重复预扣");
            }
        }

        @Override public void change(Hold old, Hold next) {
            if (!holds.replace(old.requestId(), old, next)) throw new IllegalStateException("状态冲突");
        }

        @Override public void post(Hold h, Bill b) {
            if (bills.putIfAbsent(h.requestId(), b) != null) throw new IllegalStateException("重复账单");
            account = new Account(account.balance().subtract(b.cost()),
                    account.spent().add(b.cost()), account.rate());
            basis = basis.add(b.costBasis());
            overage = overage.add(h.overage());
        }

        @Override public Snapshot snapshot() {
            return new Snapshot(account.balance(), openExcept(null), account.spent(), bills.size(), basis, overage);
        }
    }
}
