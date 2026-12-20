package io.github.xhjiang.billing.infrastructure.memory;

import static java.math.BigDecimal.ZERO;

import io.github.xhjiang.billing.application.port.Ledger;
import io.github.xhjiang.billing.application.port.LedgerTransaction;
import io.github.xhjiang.billing.domain.model.AccountSnapshot;
import io.github.xhjiang.billing.domain.model.BalanceHold;
import io.github.xhjiang.billing.domain.model.BillingAccount;
import io.github.xhjiang.billing.domain.model.BillingRecord;
import io.github.xhjiang.billing.domain.model.HoldStatus;
import io.github.xhjiang.billing.domain.model.Settlement;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** 每个用户一把进程内锁。仅用于学习和单进程测试，重启丢失数据。 */
public final class MemoryLedger implements Ledger {
    private static final class Row {
        State state;

        Row(BillingAccount account) {
            state = new State(account);
        }
    }

    private final Map<Long, Row> users = new ConcurrentHashMap<>();

    public void open(long userId, BigDecimal balance, BigDecimal rate) {
        if (users.putIfAbsent(userId, new Row(new BillingAccount(userId, balance, ZERO, rate)))
                != null) {
            throw new IllegalArgumentException("用户已经存在");
        }
    }

    @Override
    public <T> T withAccount(long userId, Function<LedgerTransaction, T> work) {
        Row row = users.get(userId);
        if (row == null) {
            throw new IllegalArgumentException("账户不存在");
        }
        synchronized (row) {
            // 只操作副本。异常时丢弃副本，模拟数据库回滚。
            State draft = new State(row.state);
            T result = work.apply(draft);
            row.state = draft;
            return result;
        }
    }

    private static final class State implements LedgerTransaction {
        private BillingAccount account;
        private final Map<String, BalanceHold> holds = new HashMap<>();
        private final Map<String, String> calls = new HashMap<>();
        private final Map<String, BillingRecord> bills = new HashMap<>();
        private BigDecimal basis = ZERO;
        private BigDecimal overage = ZERO;

        State(BillingAccount account) {
            this.account = account;
        }

        State(State old) {
            this(old.account);
            holds.putAll(old.holds);
            calls.putAll(old.calls);
            bills.putAll(old.bills);
            basis = old.basis;
            overage = old.overage;
        }

        @Override
        public BillingAccount account() {
            return account;
        }

        @Override
        public BalanceHold findByRequestId(String requestId) {
            return holds.get(requestId);
        }

        @Override
        public BalanceHold findByCallId(String callId) {
            return holds.get(calls.get(callId));
        }

        @Override
        public BigDecimal sumOpenHoldsExcluding(String exceptId) {
            return holds.values().stream()
                    .filter(
                            hold ->
                                    hold.status() == HoldStatus.OPEN
                                            && !hold.requestId().equals(exceptId))
                    .map(BalanceHold::amount)
                    .reduce(ZERO, BigDecimal::add);
        }

        @Override
        public void insertHold(BalanceHold hold) {
            if (holds.putIfAbsent(hold.requestId(), hold) != null
                    || calls.putIfAbsent(hold.request().callId(), hold.requestId()) != null) {
                throw new IllegalStateException("重复预扣");
            }
        }

        @Override
        public void updateHold(BalanceHold old, BalanceHold next) {
            if (!holds.replace(old.requestId(), old, next)) {
                throw new IllegalStateException("状态冲突");
            }
        }

        @Override
        public void recordSettlement(BalanceHold previous, Settlement settlement) {
            BalanceHold hold = settlement.hold();
            BillingRecord bill = settlement.bill();
            if (bills.putIfAbsent(hold.requestId(), bill) != null)
                throw new IllegalStateException("重复账单");
            account = account.debit(bill.cost());
            basis = basis.add(bill.costBasis());
            overage = overage.add(hold.overage());
            updateHold(previous, hold);
        }

        @Override
        public AccountSnapshot snapshot() {
            return new AccountSnapshot(
                    account.balance(),
                    totalOpenHolds(),
                    account.spent(),
                    bills.size(),
                    basis,
                    overage);
        }
    }
}
