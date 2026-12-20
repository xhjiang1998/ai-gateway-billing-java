package io.github.xhjiang.billing.domain.model;

import static io.github.xhjiang.billing.support.BillingFixtures.ACTUAL;
import static io.github.xhjiang.billing.support.BillingFixtures.PLAN;
import static io.github.xhjiang.billing.support.BillingFixtures.TIME;
import static io.github.xhjiang.billing.support.BillingFixtures.sample;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import static java.math.BigDecimal.ONE;
import static java.math.BigDecimal.ZERO;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

class BalanceHoldTest {
    private final BillingAccount account = new BillingAccount(1, ONE, ZERO, ONE);
    private final BalanceHold hold =
            account.reserve("request-1", sample(1, "turn-1"), PLAN, ZERO, TIME);

    @Test
    void cannotReserveOrSettleForAnotherAccount() {
        BillingAccount other = new BillingAccount(2, ONE, ZERO, ONE);
        assertThrows(
                IllegalArgumentException.class,
                () -> other.reserve("other", hold.request(), PLAN, ZERO, TIME));
        assertThrows(
                IllegalArgumentException.class,
                () -> hold.settle("mock", ACTUAL, TIME, other, ZERO, TIME));
    }

    @Test
    void expirationUsesStrictCutoffAndAllowsLateSettlement() {
        Instant later = TIME.plusSeconds(600);
        assertSame(hold, hold.expire(TIME, later));
        assertThrows(IllegalArgumentException.class, () -> hold.expire(later, TIME));
        BalanceHold expired = hold.expire(TIME.plusSeconds(1), later);
        assertEquals(HoldStatus.EXPIRED, expired.status());
        Settlement late = expired.settle("mock", ACTUAL, TIME, account, ONE, later);
        assertEquals(HoldStatus.SETTLED, late.hold().status());
        assertEquals(0, late.bill().cost().signum());
        assertEquals(0, new BigDecimal("0.128").compareTo(late.hold().overage()));
    }

    @Test
    void releaseAndSettlementAreFinal() {
        BalanceHold released = hold.release(TIME);
        BalanceHold settled = hold.settle("mock", ACTUAL, TIME, account, ZERO, TIME).hold();
        for (BalanceHold closed : List.of(released, settled)) {
            assertSame(closed, closed.release(TIME));
            assertSame(closed, closed.expire(TIME.plusSeconds(1), TIME.plusSeconds(2)));
            assertThrows(
                    IllegalStateException.class,
                    () -> closed.settle("mock", ACTUAL, TIME, account, ZERO, TIME));
        }
    }

    @Test
    void usesReservedRateEvenWhenAccountRateChanges() {
        BillingAccount changed = new BillingAccount(1, ONE, ZERO, BigDecimal.TEN);
        Settlement settlement = hold.settle("mock", ACTUAL, TIME, changed, ZERO, TIME);
        assertEquals(0, new BigDecimal("0.128").compareTo(settlement.bill().cost()));
    }
}
