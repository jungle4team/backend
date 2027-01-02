package com.stock.api.order.mock;

import com.stock.api.order.port.OrderGateway;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader;
import com.stock.api.order.port.VirtualBalanceReader.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Reuse for the team mock server adapter with an isolated, funded virtual account and no trade feed. */
abstract class VirtualOrderGatewayContract {
    protected static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    protected final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    private final Key key = new Key(account, UUID.randomUUID());
    private final LimitOrder buy = new LimitOrder(key, "005930", DAY, Side.BUY, 100, 10);

    protected record Fixture(OrderGateway orders, VirtualBalanceReader balances) {}
    protected abstract Fixture connect(Balance initial);

    private Fixture fixture() {
        return connect(new Balance(account, 1_000, 0, Map.of("005930", new Position(3, 0, BigDecimal.TEN))));
    }

    @Test void concurrentOrdersCannotSpendTheSameCash() throws Exception {
        var f = fixture();
        var other = new LimitOrder(new Key(account, UUID.randomUUID()), "005930", DAY, Side.BUY, 100, 10);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> { start.await(); return f.orders().submit(buy); });
            var two = pool.submit(() -> { start.await(); return f.orders().submit(other); });
            start.countDown();
            assertEquals(Set.of(State.OPEN, State.REJECTED),
                    Set.of(one.get(5, TimeUnit.SECONDS).state(), two.get(5, TimeUnit.SECONDS).state()));
        }
        assertEquals(1_000, f.balances().balance(account).reservedCash());
    }

    @Test void cashIsReservedOnceAndRejectionStaysRejectedAfterCancellation() {
        var f = fixture();
        var gateway = f.orders();
        var before = f.balances().balance(account);
        gateway.submit(buy);
        gateway.submit(buy);
        assertEquals(0, f.balances().balance(account).availableCash());
        assertEquals(1_000, f.balances().balance(account).reservedCash());
        var extra = new LimitOrder(new Key(account, UUID.randomUUID()), "005930", DAY, Side.BUY, 1, 1);
        var denied = gateway.submit(extra);
        assertEquals(State.REJECTED, denied.state());
        assertEquals(Rejection.INSUFFICIENT_CASH, denied.rejection().orElseThrow());
        assertThrows(IllegalStateException.class, () -> gateway.cancel(extra.key()));
        gateway.cancel(key);
        gateway.cancel(key);
        assertEquals(denied, gateway.submit(extra));
        assertEquals(before, f.balances().balance(account));
    }

    @Test void sellReservationPreventsOversellingAndCancelReleasesOnlyThatOrder() {
        var f = fixture();
        var gateway = f.orders();
        var before = f.balances().balance(account);
        var sell = new LimitOrder(key, "005930", DAY, Side.SELL, 100, 2);
        gateway.submit(sell);
        assertEquals(1, f.balances().balance(account).position("005930").sellableQuantity());
        var extra = new LimitOrder(new Key(account, UUID.randomUUID()), "005930", DAY, Side.SELL, 100, 2);
        assertEquals(Rejection.INSUFFICIENT_QUANTITY, gateway.submit(extra).rejection().orElseThrow());
        var last = new LimitOrder(new Key(account, UUID.randomUUID()), "005930", DAY, Side.SELL, 100, 1);
        gateway.submit(last);
        gateway.cancel(key);
        assertEquals(2, f.balances().balance(account).position("005930").sellableQuantity());
        gateway.cancel(last.key());
        assertEquals(before, f.balances().balance(account));
    }

    @Test void submitLookupAndCancelUseOneAccountScopedKey() {
        OrderGateway gateway = fixture().orders();
        assertTrue(gateway.find(key).isEmpty());
        var receipt = gateway.submit(buy);
        assertEquals(State.OPEN, receipt.state());
        assertEquals(buy, receipt.order());
        assertEquals(receipt, gateway.submit(buy));
        var conflict = new LimitOrder(key, buy.symbol(), DAY, Side.BUY, 99, buy.quantity());
        assertThrows(IllegalArgumentException.class, () -> gateway.submit(conflict));
        assertEquals(receipt, gateway.find(key).orElseThrow());

        var canceled = gateway.cancel(key);
        assertEquals(State.CANCELED, canceled.state());
        assertEquals(canceled, gateway.find(key).orElseThrow());
        assertEquals(canceled, gateway.submit(buy));
    }

    @Test void brokerReferenceCannotSubmitReadOrCancelEvenWithSameClientOrderId() {
        OrderGateway gateway = fixture().orders();
        var receipt = gateway.submit(buy);
        var brokerKey = new Key(new BrokerAccount(42L), key.clientOrderId());
        var live = new LimitOrder(brokerKey, buy.symbol(), DAY, Side.BUY, 100, 10);
        assertThrows(IllegalArgumentException.class, () -> gateway.submit(live));
        assertThrows(IllegalArgumentException.class, () -> gateway.find(brokerKey));
        assertThrows(IllegalArgumentException.class, () -> gateway.cancel(brokerKey));
        assertEquals(receipt, gateway.find(key).orElseThrow());
    }
}
