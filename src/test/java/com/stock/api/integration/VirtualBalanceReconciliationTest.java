package com.stock.api.integration;

import com.stock.api.account.MockOrderAccount;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.OrderBook.Level;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.stream.*;
import com.stock.api.order.mock.MockOrderClient;
import com.stock.api.order.mock.MockOrderServer;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import com.stock.api.order.port.VirtualBalanceReader.Position;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VirtualBalanceReconciliationTest {
    private static final String SYMBOL = SAMSUNG.symbol();
    private static final long LIMIT = 70_000;
    private static final SubscriptionKey BOOKS =
            new SubscriptionKey(42L, SAMSUNG, Channel.BOOK, MarketDataProvider.Source.REPLAY);
    private final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    private final Clock clock = mock(Clock.class);

    private LimitOrder order(Side side, long price, long quantity) {
        return new LimitOrder(new Key(account, UUID.randomUUID()), SYMBOL, DAY, side, price, quantity);
    }

    @ParameterizedTest
    @EnumSource(Side.class)
    void reconcileFillsAndCancellationWithOtherReservations(Side side) throws Exception {
        var seed = new MockOrderAccount().initialSnapshot(SYMBOL, LIMIT);
        var initial = new Balance(account, seed.depositKrw().longValueExact(), 0,
                Map.of(SYMBOL, new Position(seed.heldQuantity(), 0, BigDecimal.valueOf(LIMIT))));
        var provider = mock(MarketDataProvider.class);
        when(provider.source()).thenReturn(BOOKS.source());
        when(provider.clock()).thenReturn(clock);
        when(provider.acquire(any())).thenAnswer(call -> new TestLease(call.getArgument(0)));
        when(clock.instant()).thenReturn(OPEN);
        var token = UUID.randomUUID().toString();
        try (var server = new MockOrderServer(0, token, provider, BOOKS.accountId(), initial);
             var client = new MockOrderClient(server.port(), token)) {
            // Recreate the account fixture's reservations through orders outside the test spread.
            assertEquals(State.OPEN, client.submit(order(Side.BUY, 50_000, 4)).state());
            assertEquals(State.OPEN, client.submit(order(Side.SELL, 90_000, 2)).state());
            var before = client.balance(account);
            assertEquals(initial.cash(), before.cash());
            assertEquals(seed.heldQuantity(), before.position(SYMBOL).quantity());
            assertEquals(seed.buyableAmountKrw().longValueExact(), before.availableCash());
            assertEquals(seed.sellableQuantity(), before.position(SYMBOL).sellableQuantity());

            var first = order(side, LIMIT, 2);
            var second = order(side, LIMIT, 4);
            assertEquals(State.OPEN, client.submit(first).state());
            assertEquals(State.OPEN, client.submit(second).state());
            reconcile(client, before, first, second, State.OPEN, 0);

            // Both orders share the first price level. The second also fills at a different price.
            server.onBook(book(side, 1, 1));
            var partial = reconcile(client, before, first, second, State.PARTIALLY_FILLED, 2);
            assertEquals(2, partial.executions().size());
            assertEquals(partial, client.submit(second));
            server.onBook(book(side, 2, 1));
            assertEquals(partial, reconcile(client, before, first, second, State.PARTIALLY_FILLED, 2));

            server.onBook(book(side, 3, 2));
            var latest = reconcile(client, before, first, second, State.PARTIALLY_FILLED, 3);
            assertTrue(latest.advances(partial));
            var canceled = client.cancel(second.key());
            assertEquals(latest.executions(), canceled.executions());
            assertEquals(canceled, reconcile(client, before, first, second, State.CANCELED, 3));

            // Also check the scripted prices independently of the two HTTP responses.
            var end = client.balance(account);
            assertEquals(side == Side.BUY ? 650_800 : 1_350_800, end.cash());
            assertEquals(side == Side.BUY ? 15 : 5, end.position(SYMBOL).quantity());
        }
    }

    // Recompute from the same baseline and one cumulative receipt per order on every read.
    private Receipt reconcile(MockOrderClient client, Balance before, LimitOrder first, LimitOrder second,
                              State state, long secondFilled) {
        var firstReceipt = client.find(first.key()).orElseThrow();
        var secondReceipt = client.find(second.key()).orElseThrow();
        assertEquals(first, firstReceipt.order());
        assertEquals(second, secondReceipt.order());
        assertEquals(state == State.OPEN ? State.OPEN : State.FILLED, firstReceipt.state());
        assertEquals(state, secondReceipt.state());
        assertEquals(secondFilled, secondReceipt.filledQuantity());
        var after = client.balance(account);
        long amount = 0;
        for (var receipt : List.of(firstReceipt, secondReceipt)) {
            for (var execution : receipt.executions()) {
                amount += execution.fill().price() * execution.fill().quantity();
            }
        }
        long filled = firstReceipt.filledQuantity() + secondReceipt.filledQuantity();
        long open = firstReceipt.remainingQuantity() + secondReceipt.remainingQuantity();
        boolean buy = first.side() == Side.BUY;
        long cash = before.cash() + (buy ? -amount : amount);
        long held = before.position(SYMBOL).quantity() + (buy ? filled : -filled);
        long reservedCash = before.reservedCash() + (buy ? open * LIMIT : 0);
        long reservedShares = before.position(SYMBOL).reservedQuantity() + (buy ? 0 : open);
        var position = after.position(SYMBOL);
        assertAll(first.side() + " " + SYMBOL + " " + state + " 누적 " + filled + "주 " + amount + "원",
                () -> assertEquals(cash, after.cash(), "예수금 · 실제 체결 대금"),
                () -> assertEquals(held, position.quantity(), "보유 수량 · 누적 체결량"),
                () -> assertEquals(reservedCash, after.reservedCash(), "예약금 · 미체결 매수분"),
                () -> assertEquals(reservedShares, position.reservedQuantity(), "예약 수량 · 미체결 매도분"),
                () -> assertEquals(cash - reservedCash, after.availableCash(), "매수 가능 금액"),
                () -> assertEquals(held - reservedShares, position.sellableQuantity(), "매도 가능 수량"));
        return secondReceipt;
    }

    private MarketEvent.Book book(Side side, int second, long secondLevelSize) {
        var now = OPEN.plusSeconds(second);
        when(clock.instant()).thenReturn(now);
        boolean buy = side == Side.BUY;
        var asks = buy ? levels(new Level(69_800, 3), new Level(69_900, secondLevelSize))
                : levels(new Level(70_300, 1));
        var bids = buy ? levels(new Level(69_700, 1))
                : levels(new Level(70_200, 3), new Level(70_100, secondLevelSize));
        var book = new OrderBook(SYMBOL, now.atZone(KST).toLocalTime(), asks, bids,
                buy ? 3 + secondLevelSize : 1, buy ? 1 : 3 + secondLevelSize, 0, 0, 0, "0", "2", LIVE.phase());
        return new MarketEvent.Book(BOOKS, 1, now, LIVE, book);
    }

    private List<Level> levels(Level... prices) {
        var levels = new ArrayList<>(List.of(prices));
        while (levels.size() < 10) levels.add(new Level(0, 0));
        return levels;
    }
}
