package io.github.xhjiang.billing;

import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;

import static io.github.xhjiang.billing.Demo.*;
import static io.github.xhjiang.billing.Ledger.*;
import static io.github.xhjiang.billing.ModelGateway.*;
import static io.github.xhjiang.billing.Pricing.*;
import static java.math.BigDecimal.*;

/** 直接运行 main。不需要 -ea 或测试框架。配置了测试库时，相同断言在独立 JDBC 连接上再跑一次。 */
public final class BillingChecks {
    private static final Instant TIME = Instant.parse("2026-12-14T02:00:00Z");
    private static final Clock CLOCK = Clock.fixed(TIME, ZoneOffset.UTC);
    private static final long START = ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
    private final Ledger ledger;
    private final BillingService billing;
    private final ModelGateway gateway;
    private long lastUser = START;
    private int passed;

    private BillingChecks(Ledger ledger) {
        this.ledger = ledger;
        billing = new BillingService(ledger, CLOCK);
        gateway = new ModelGateway(billing, CLOCK);
    }

    public static void main(String[] args) throws Exception {
        new BillingChecks(new MemoryLedger()).run();
        if (System.getenv("BILLING_TEST_URL") != null) {
            Class.forName("org.postgresql.Driver");
            new BillingChecks(new PostgresLedger(BillingChecks::connection)).run();
            // 这些 SQL 只读，任意返回行都代表不满足账务不变量。
            try (Connection c = connection(); Statement s = c.createStatement()) {
                String sql = java.nio.file.Files.readString(java.nio.file.Path.of("db/reconcile.sql"));
                for (String query : sql.split(";")) {
                    if (query.isBlank()) continue;
                    try (ResultSet rows = s.executeQuery(query)) {
                        check(!rows.next(), "对账失败 " + query);
                    }
                }
            }
            System.out.println("PostgreSQL 全库对账通过");
        }
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(System.getenv("BILLING_TEST_URL"),
                System.getenv("BILLING_TEST_USER"), System.getenv("BILLING_TEST_PASSWORD"));
    }

    private long open(String balance) throws SQLException {
        long uid = ++lastUser;
        if (ledger instanceof MemoryLedger mem) {
            mem.open(uid, new BigDecimal(balance), ONE);
        } else {
            try (Connection c = connection(); PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO t_billing_account(user_id,balance) VALUES (?,?)")) {
                ps.setLong(1,uid);
                ps.setBigDecimal(2,new BigDecimal(balance));
                ps.executeUpdate();
            }
        }
        return uid;
    }

    private Hold reserve(long user, String callId) {
        return billing.reserve(sample(user, callId), PLAN).hold();
    }

    private void run() throws Exception {
        System.out.println("开始验证 " + ledger.getClass().getSimpleName());
        prices();
        competingCalls();
        repeatedDelivery();
        overage();
        lateSettlement();
        closeRace();
        rollback();
        failover();
        streamCut();
        retriesAndIsolation();
        unknownFailure();
        parallelSettlement();
        System.out.println("全部通过，共 " + passed + " 组");
    }

    private void prices() {
        check(sample(1, "a").bodyBytes() == 2997, "演示请求长度");
        eq(PLAN.estimate(2997, 1000, ONE), "0.4");
        eq(PLAN.basis(ACTUAL, TIME), "0.128");
        eq(PLAN.basis(new Usage(0, 0, 0, 1000, false), TIME), "0.10");
        Plan p = new Plan(ONE, TWO, new BigDecimal("0.50"), new BigDecimal("1.25"),
                true, new BigDecimal("0.60"), ONE, new BigDecimal("1.5"));
        eq(p.basis(new Usage(100, 40, 1000, 200, false), TIME), "0.93");
        eq(p.basis(new Usage(100, 40, 1000, 200, false), TIME.plusSeconds(36000)), "0.85");
        eq(p.target(ONE, TWO), "3");
        eq(p.estimate(2997, 1000, TWO), "9.75");
        check(EMPTY.finish(101, 17, false).equals(new Usage(26, 5, 0, 0, true)), "估算向上取整");
        pass("价格、缓存、峰谷时段与倍率");
    }

    private static final BigDecimal TWO = BigDecimal.valueOf(2);

    private void competingCalls() throws Exception {
        long uid = open("1.40");
        int winners = race(12, i -> {
            try { reserve(uid, "r" + i); return true; }
            catch (BillingService.InsufficientQuota e) { return false; }
        });
        check(winners == 3, "12 笔请求中应有 3 笔成功");
        Snapshot s = ledger.snapshot(uid);
        eq(s.balance(), "1.40");
        eq(s.frozen(), "1.20");
        eq(s.available(), "0.20");
        check(s.bills() == 0, "预扣不能生成账单");
        pass("12 笔并发预扣，3 笔通过，9 笔拒绝");
    }

    private void repeatedDelivery() throws Exception {
        long uid = open("1");
        check(race(32, i -> billing.reserve(sample(uid,"same"),PLAN).applied()) == 1, "重复预扣");
        Hold h = reserve(uid,"same");
        check(race(32, i -> billing.settle(uid,h.requestId(),"mock",ACTUAL,TIME).applied()) == 1, "重复结算");
        check(!billing.release(uid, h.requestId()).applied(), "结算后不能释放");
        Snapshot s = ledger.snapshot(uid);
        check(s.bills() == 1, "账单数");
        eq(s.frozen(),"0"); eq(s.balance(),"0.872"); eq(s.spent(),"0.128"); eq(s.basis(),"0.128");
        pass("32 次同 ID 预扣与 32 次结算各生效一次");
    }

    private void overage() throws Exception {
        long uid = open("1");
        Hold a = reserve(uid, "a");
        reserve(uid, "b");
        billing.settle(uid, a.requestId(), "mock", Usage.chat(6000, 0, 1000), TIME);
        Snapshot s = ledger.snapshot(uid);
        eq(s.frozen(),"0.40"); eq(s.balance(),"0.40"); eq(s.spent(),"0.60");
        eq(s.basis(),"0.90"); eq(s.overage(),"0.30");
        pass("应收 0.90，实扣 0.60，保护其他预扣 0.40");
    }

    private void lateSettlement() throws Exception {
        long uid = open("0.4");
        Hold a = reserve(uid, "old");
        check(!billing.expire(uid, a.requestId(), TIME.minusSeconds(1)).applied(), "过早清理");
        Clock later = Clock.offset(CLOCK, Duration.ofMinutes(11));
        BillingService cleaner = new BillingService(ledger, later);
        check(cleaner.expire(uid,a.requestId(), TIME.plusSeconds(60)).applied(), "超时未清理");
        reserve(uid, "new");
        check(cleaner.settle(uid,a.requestId(),"mock",ACTUAL,TIME).applied(), "迟到结算未生效");
        Snapshot s = ledger.snapshot(uid);
        eq(s.balance(),"0.40"); eq(s.frozen(),"0.40"); eq(s.overage(),"0.128");
        pass("过期释放、迟到结算与在途保护");
    }

    private void closeRace() throws Exception {
        long uid = open("1");
        String id = reserve(uid,"duel").requestId();
        int winners = race(2, i -> i == 0 ? billing.release(uid,id).applied()
                : billing.settle(uid,id,"mock",ACTUAL,TIME).applied());
        check(winners == 1, "释放和结算都生效");
        Hold h = reserve(uid, "duel");
        Snapshot s = ledger.snapshot(uid);
        boolean paid = h.status() == Status.SETTLED;
        check((paid || h.status() == Status.RELEASED) && s.bills() == (paid ? 1 : 0), "状态与账单");
        eq(s.balance(),paid ? "0.872" : "1");
        eq(s.frozen(),"0");
        pass("释放和结算并发时只有一个终态");
    }

    private void rollback() throws Exception {
        long uid = open("1");
        String id = reserve(uid, "rollback").requestId();
        expect(ForcedFailure.class, () -> ledger.withAccount(uid, tx -> {
            Hold old = tx.byRequest(id);
            Hold settled = old.close(Status.SETTLED, ONE, ONE, TIME);
            tx.post(settled, new Bill("mock", ACTUAL, TWO, ONE));
            tx.change(old, settled);
            throw new ForcedFailure();
        }));
        Snapshot s = ledger.snapshot(uid);
        eq(s.frozen(), "0.4"); eq(s.balance(), "1"); eq(s.basis(), "0"); eq(s.overage(), "0");
        check(s.bills() == 0, "未回滚账单");
        check(billing.settle(uid, id, "mock", ACTUAL, TIME).applied(), "未能重新结算");
        pass("写入账单后故障，整段事务回滚");
    }

    private void failover() throws Exception {
        long uid = open("1");
        AtomicInteger calls = new AtomicInteger();
        List<String> ids = new ArrayList<>();
        Provider limited = id -> {
            calls.incrementAndGet(); ids.add(id);
            return new Attempt("p1", Outcome.RETRY_BEFORE_COMMIT, EMPTY, 0);
        };
        Provider success = id -> {
            calls.incrementAndGet(); ids.add(id);
            return new Attempt("p2", Outcome.COMPLETE, ACTUAL, 120);
        };
        Request req = sample(uid,"retry");
        Receipt r = gateway.execute(req,PLAN,List.of(limited,success));
        check(r.attempts() == 2 && ids.get(0).equals(ids.get(1)), "切换未复用内部 ID");
        check(gateway.execute(req,PLAN,List.of(success)).replayed() && calls.get() == 2, "调用重放");
        Receipt released = gateway.execute(sample(uid,"fail"),PLAN,List.of(limited,limited));
        check(released.hold().status() == Status.RELEASED, "失败未释放");
        check(!billing.settle(uid,released.hold().requestId(),"mock",ACTUAL,TIME).applied(), "释放后重复收费");
        check(ledger.snapshot(uid).bills() == 1, "失败切换账单数");
        pass("首个事件前切换、业务幂等与全部失败释放");
    }

    private void streamCut() throws Exception {
        long uid = open("1");
        Receipt receipt = gateway.execute(sample(uid, "stream"), PLAN, List.of(
                id -> new Attempt("p1", Outcome.INTERRUPTED, EMPTY, 16),
                id -> { throw new AssertionError("已经输出不能重试"); }));
        // ceil(2997/4)=750，ceil(16/4)=4。
        eq(receipt.hold().charged(), "0.0762");
        check(ledger.snapshot(uid).bills() == 1, "断流账单");
        pass("流中断时估算计费，禁止重放");
    }

    private void retriesAndIsolation() throws Exception {
        long uid = open("1"), other = open("1");
        Hold a = reserve(uid, "same");
        Request changed = Request.fromBody(uid, "key001", "same", "chat-demo", "other", 1000);
        expect(BillingService.IdempotencyConflict.class, () -> billing.reserve(changed,PLAN));
        expect(IllegalArgumentException.class, () -> billing.release(other, a.requestId()));
        check(!reserve(other,"same").requestId().equals(a.requestId()), "跨用户互相影响");
        billing.settle(uid,a.requestId(),"p",ACTUAL,TIME);
        billing.settle(uid,reserve(uid,"new").requestId(),"p",ACTUAL,TIME);
        eq(ledger.snapshot(uid).balance(), "0.744");
        pass("相同调用 ID 请求冲突、跨账户隔离、不同轮次独立计费");
    }

    private void unknownFailure() throws Exception {
        long uid = open("1");
        expect(ForcedFailure.class, () -> gateway.execute(sample(uid,"unknown"),PLAN,
                List.of(id -> { throw new ForcedFailure(); })));
        eq(ledger.snapshot(uid).frozen(), "0.40");
        check(gateway.execute(sample(uid,"unknown"),PLAN,
                List.of(id -> { throw new AssertionError("未知结果不能自动重新推理"); })).replayed(), "复用原调用");
        pass("用量未知时保留冻结，等待核对");
    }

    private void parallelSettlement() throws Exception {
        long uid = open("0.8");
        List<Hold> holds = List.of(reserve(uid,"a"), reserve(uid,"b"));
        check(race(2, i -> billing.settle(uid,holds.get(i).requestId(),"p",
                Usage.chat(6000,0,1000),TIME).applied()) == 2, "两笔应分别结算");
        Snapshot s = ledger.snapshot(uid);
        eq(s.balance(),"0"); eq(s.spent(),"0.8"); eq(s.overage(),"1.0"); eq(s.basis(),"1.8");
        pass("同账户两笔不同请求并发结算不透支");
    }

    private static int race(int count, IntPredicate action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count), start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        try {
            for (int n = 0; n < count; n++) {
                int index = n;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return action.test(index);
                }));
            }
            check(ready.await(15,TimeUnit.SECONDS), "线程未就绪");
            start.countDown();
            int wins = 0;
            for (Future<Boolean> f : futures) if (f.get(45,TimeUnit.SECONDS)) wins++;
            return wins;
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    private static final class ForcedFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static void expect(Class<? extends RuntimeException> expected, Runnable action) {
        try { action.run(); }
        catch (RuntimeException failure) {
            if (expected.isInstance(failure)) return;
            throw failure;
        }
        throw new AssertionError("没有抛出 " + expected.getName());
    }

    private static void eq(BigDecimal actual, String expected) {
        check(actual.compareTo(new BigDecimal(expected)) == 0, "期望 " + expected + "，实得 " + actual);
    }

    private static void check(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }

    private void pass(String description) {
        System.out.println("PASS " + (++passed) + "  " + description);
    }
}
