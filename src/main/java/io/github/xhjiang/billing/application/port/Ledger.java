package io.github.xhjiang.billing.application.port;

import io.github.xhjiang.billing.domain.model.AccountSnapshot;

import java.util.function.Function;

/** 同一账户的回调串行执行，成功后原子提交。可能重试，回调内不得调用外部服务。 */
public interface Ledger {
    <T> T withAccount(long userId, Function<LedgerTransaction, T> work);

    default AccountSnapshot snapshot(long userId) {
        return withAccount(userId, LedgerTransaction::snapshot);
    }
}
