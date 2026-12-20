package io.github.xhjiang.billing.domain.model;

/** 同一次结算产生的终态和账单必须一起持久化。 */
public record Settlement(BalanceHold hold, BillingRecord bill) {
    public Settlement {
        if (hold.status() != HoldStatus.SETTLED || hold.charged().compareTo(bill.cost()) != 0) {
            throw new IllegalArgumentException("冻结与账单不一致");
        }
    }
}
