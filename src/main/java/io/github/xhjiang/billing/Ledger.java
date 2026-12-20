package io.github.xhjiang.billing;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;

import static io.github.xhjiang.billing.Pricing.*;

/** 只有 withAccount 内部能操作账本。实现必须先锁账户，再读冻结记录，并保证整段原子提交。 */
public interface Ledger {
    enum Status { OPEN, SETTLED, RELEASED, EXPIRED }

    /** 接口层完成身份和模型权限校验后传入。callId 由客户端为每一轮推理生成。 */
    record Request(long userId, String keyId, String callId, String modelId,
                   String bodyHash, int bodyBytes, int maxOutput) {
        public Request {
            if (userId <= 0 || bodyBytes <= 0 || maxOutput <= 0 || keyId.isBlank()
                    || callId.isBlank() || modelId.isBlank() || !bodyHash.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("请求信息不完整");
            }
        }

        /** 只保留摘要和字节长度。相同调用 ID 配合不同原始请求体会被拒绝。 */
        public static Request fromBody(long userId, String keyId, String callId, String modelId,
                                       String body, int maxOutput) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            try {
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
                return new Request(userId, keyId, callId, modelId,
                        HexFormat.of().formatHex(hash), bytes.length, maxOutput);
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    record Account(BigDecimal balance, BigDecimal spent, BigDecimal rate) {
        public Account {
            if (balance.signum() < 0 || spent.signum() < 0 || rate.signum() <= 0) {
                throw new IllegalArgumentException("账户金额或倍率错误");
            }
            balance = balance.setScale(12);
            spent = spent.setScale(12);
            rate = rate.setScale(12);
        }
    }

    record Hold(String requestId, Request request, Plan plan, BigDecimal rate,
                BigDecimal amount, Status status, BigDecimal charged, BigDecimal overage,
                Instant createdAt, Instant closedAt) {
        Hold close(Status next, BigDecimal paid, BigDecimal unpaid, Instant now) {
            return new Hold(requestId, request, plan, rate, amount, next, paid, unpaid, createdAt, now);
        }
    }

    record Bill(String provider, Usage usage, BigDecimal costBasis, BigDecimal cost) {
        public Bill {
            if (Objects.requireNonNull(provider).isBlank()) throw new IllegalArgumentException("缺少供应商");
        }
    }

    record Snapshot(BigDecimal balance, BigDecimal frozen, BigDecimal spent, int bills,
                    BigDecimal basis, BigDecimal overage) {
        public BigDecimal available() { return balance.subtract(frozen); }
    }

    @FunctionalInterface
    interface Work<T> { T apply(Tx tx) throws java.sql.SQLException; }

    interface Tx {
        Account account();
        Hold byRequest(String requestId) throws java.sql.SQLException;
        Hold byCall(String callId) throws java.sql.SQLException;
        BigDecimal openExcept(String exceptRequestId) throws java.sql.SQLException;
        void insert(Hold hold) throws java.sql.SQLException;
        void change(Hold old, Hold next) throws java.sql.SQLException;
        void post(Hold settled, Bill bill) throws java.sql.SQLException;
        Snapshot snapshot() throws java.sql.SQLException;
    }

    <T> T withAccount(long userId, Work<T> work);

    default Snapshot snapshot(long userId) {
        return withAccount(userId, Tx::snapshot);
    }
}
