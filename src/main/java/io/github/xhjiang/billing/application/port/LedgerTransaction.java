package io.github.xhjiang.billing.application.port;

import io.github.xhjiang.billing.domain.model.AccountSnapshot;
import io.github.xhjiang.billing.domain.model.BalanceHold;
import io.github.xhjiang.billing.domain.model.BillingAccount;
import io.github.xhjiang.billing.domain.model.Settlement;

import java.math.BigDecimal;

/** 仅在 withAccount 回调中有效，所有查询限定在当前账户内。 */
public interface LedgerTransaction {
    BillingAccount account();

    BalanceHold findByRequestId(String requestId);

    BalanceHold findByCallId(String callId);

    BigDecimal sumOpenHoldsExcluding(String requestId);

    default BigDecimal totalOpenHolds() {
        return sumOpenHoldsExcluding(null);
    }

    void insertHold(BalanceHold hold);

    void updateHold(BalanceHold previous, BalanceHold next);

    /** 扣款、账单、差额与冻结终态作为一次操作写入。 */
    void recordSettlement(BalanceHold previous, Settlement settlement);

    AccountSnapshot snapshot();
}
