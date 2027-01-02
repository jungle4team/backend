package com.stock.api.order.mock;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.OrderBook.Level;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.recovery.MarketRecovery.Connection;
import com.stock.api.market.recovery.MarketRecovery.Freshness;
import com.stock.api.market.recovery.MarketRecovery.Status;
import com.stock.api.market.stream.MarketDataProvider.Source;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.*;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InMemoryMockOrdersTest {
    private static final SubscriptionKey BOOKS = new SubscriptionKey(42L, SAMSUNG, Channel.BOOK);
    private final Clock clock = mock(Clock.class);
    private final InMemoryMockOrders orders = new InMemoryMockOrders(clock, Duration.ofSeconds(5));
    private final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    private final Key key = new Key(account, UUID.randomUUID());
    private final TestLease lease = new TestLease(BOOKS);
    private final LimitOrder buy = new LimitOrder(key, "005930", DAY, Side.BUY, 100, 10);

    @BeforeEach void seed() {
        orders.seed(start(account));
    }

    private Balance start(VirtualAccount owner) {
        return new Balance(owner, 1_000, 0, Map.of("005930", new Position(10, 0, BigDecimal.valueOf(95))));
    }

    private void at(Instant now) { when(clock.instant()).thenReturn(now); }
    private List<Receipt> accept(MarketEvent.Book event) { return orders.onBook(account, lease, event); }

    private MarketEvent.Book book(long second, long ask, long bid) {
        return book(BOOKS, 1, second, new Level(ask, 10), new Level(bid, 10), LIVE);
    }

    private MarketEvent.Book book(SubscriptionKey source, long generation, long second,
                                  Level ask, Level bid, Status status) {
        var time = OPEN.plusSeconds(second).atZone(KST).toLocalTime();
        var book = new OrderBook(source.market().symbol(), time, Collections.nCopies(10, ask),
                Collections.nCopies(10, bid), ask.quantity(), bid.quantity(), 0, 0, 123, "0", "2", status.phase());
        return new MarketEvent.Book(source, generation, OPEN.plusSeconds(second), status, book);
    }

    private MarketEvent.Book depth(int second, List<Level> asks, List<Level> bids) {
        var instant = OPEN.plusSeconds(second);
        at(instant);
        var book = new OrderBook("005930", instant.atZone(KST).toLocalTime(), padded(asks), padded(bids),
                asks.stream().mapToLong(Level::quantity).sum(), bids.stream().mapToLong(Level::quantity).sum(),
                0, 0, 123, "0", "2", LIVE.phase());
        return new MarketEvent.Book(BOOKS, 1, instant, LIVE, book);
    }

    private List<Level> padded(List<Level> levels) {
        var copy = new java.util.ArrayList<>(levels);
        while (copy.size() < 10) copy.add(new Level(0, 0));
        return copy;
    }

    @Test void oneEligibleShareIsNotTenAndCancelOnlyReleasesTheRemainingNine() {
        at(OPEN);
        orders.submit(buy);
        var asks = java.util.stream.LongStream.range(100, 110).mapToObj(price -> new Level(price, 1)).toList();
        var bids = List.of(new Level(99, 3));
        var update = depth(1, asks, bids);
        var partial = accept(update).getFirst();
        assertEquals(State.PARTIALLY_FILLED, partial.state());
        assertEquals(1, partial.filledQuantity());
        assertEquals(9, partial.remainingQuantity());
        assertEquals(900, orders.balance(account).cash());
        assertEquals(900, orders.balance(account).reservedCash());
        assertTrue(accept(update).isEmpty());
        assertTrue(accept(depth(2, asks, bids)).isEmpty());
        assertEquals(partial, orders.submit(buy));
        var canceled = orders.cancel(key);
        assertTrue(canceled.advances(partial));
        assertEquals(1, canceled.filledQuantity());
        assertEquals(0, canceled.remainingQuantity());
        assertEquals(canceled, orders.cancel(key));
        assertEquals(900, orders.balance(account).availableCash());
        assertEquals(11, orders.balance(account).position("005930").quantity());
        assertTrue(accept(depth(3, List.of(new Level(100, 50)), bids)).isEmpty());
    }

    @Test void buySweepsPricesInOrderAndOnlyNewDepthFillsTheRemainder() {
        at(OPEN);
        orders.submit(buy);
        var bids = List.of(new Level(97, 10));
        var first = accept(depth(1, List.of(new Level(98, 2), new Level(99, 4), new Level(101, 10)), bids)).getFirst();
        assertEquals(List.of(new Execution("1", new Fill(98, 2, OPEN.plusSeconds(1))),
                new Execution("2", new Fill(99, 4, OPEN.plusSeconds(1)))), first.executions());
        assertEquals(400, orders.balance(account).reservedCash());
        assertEquals(8, orders.balance(account).availableCash());
        var next = accept(depth(2, List.of(new Level(99, 5), new Level(100, 3)), bids)).getFirst();
        assertTrue(next.advances(first));
        assertEquals(State.FILLED, next.state());
        assertEquals(new Execution("3", new Fill(99, 1, OPEN.plusSeconds(2))), next.executions().get(2));
        assertEquals(new Execution("4", new Fill(100, 3, OPEN.plusSeconds(2))), next.executions().get(3));
        assertEquals(9, orders.balance(account).availableCash());
        assertEquals(0, orders.balance(account).reservedCash());
        assertEquals(new Position(20, 0, new BigDecimal("97.05")), orders.balance(account).position("005930"));
    }

    @Test void ordersShareDepthInFifoOrderEvenAtIdenticalAcceptanceTimes() {
        at(OPEN);
        var second = new Key(account, UUID.randomUUID());
        orders.submit(new LimitOrder(key, "005930", DAY, Side.BUY, 100, 4));
        orders.submit(new LimitOrder(second, "005930", DAY, Side.BUY, 100, 6));
        var bids = List.of(new Level(99, 1));
        var both = accept(depth(1, List.of(new Level(100, 6)), bids));
        assertEquals(List.of(key, second), both.stream().map(r -> r.order().key()).toList());
        assertEquals(4, both.getFirst().filledQuantity());
        assertEquals(2, both.getLast().filledQuantity());
        assertTrue(accept(depth(2, List.of(new Level(100, 4)), bids)).isEmpty());
        var increased = accept(depth(3, List.of(new Level(100, 5)), bids)).getFirst();
        assertEquals(3, increased.filledQuantity());
        assertEquals(300, orders.balance(account).reservedCash());
        assertEquals(State.FILLED, accept(depth(4, List.of(new Level(100, 8)), bids)).getFirst().state());
        assertEquals(0, orders.balance(account).cash());
    }

    @Test void duplicateAskCannotRestoreAnAlreadyConsumedDeeperLevel() {
        at(OPEN);
        orders.submit(buy);
        var bids = List.of(new Level(98, 1));
        var best = new Level(99, 1);
        var next = new Level(100, 1);
        var asks = List.of(best, next);
        var partial = accept(depth(1, asks, bids)).getFirst();
        assertEquals(2, partial.filledQuantity());
        assertTrue(accept(depth(2, List.of(best, best, next), bids)).isEmpty());
        assertTrue(accept(depth(3, asks, bids)).isEmpty());
        assertEquals(partial, orders.find(key).orElseThrow());
        assertEquals(800, orders.balance(account).reservedCash());
    }

    @Test void onlyValidTrailingPaddingConfirmsWithdrawalOfAConsumedBid() {
        at(OPEN);
        orders.submit(new LimitOrder(key, "005930", DAY, Side.SELL, 100, 10));
        var asks = List.of(new Level(102, 1));
        var best = new Level(101, 1);
        var next = new Level(100, 1);
        var bids = List.of(best, next);
        assertEquals(2, accept(depth(1, asks, bids)).getFirst().filledQuantity());
        assertTrue(accept(depth(2, asks, List.of(best, new Level(99, 1), next))).isEmpty());
        assertTrue(accept(depth(3, asks, bids)).isEmpty());
        assertTrue(accept(depth(4, asks, List.of(best, new Level(0, 0), next))).isEmpty());
        assertTrue(accept(depth(5, asks, bids)).isEmpty());
        // A clean withdrawal followed by a new quote makes one share available again.
        assertTrue(accept(depth(6, asks, List.of(best))).isEmpty());
        assertEquals(3, accept(depth(7, asks, bids)).getFirst().filledQuantity());
    }

    @Test void noDuplicateLiquidityWhenAPriceTemporarilyMovesOutsideTheVisibleTenLevels() {
        at(OPEN);
        orders.submit(buy);
        var bids = List.of(new Level(89, 1));
        var asks = List.of(new Level(100, 1));
        assertEquals(1, accept(depth(1, asks, bids)).getFirst().filledQuantity());
        // Shift the consumed price beyond the ten best asks without letting the next order use it again.
        orders.cancel(key);
        var shifted = java.util.stream.LongStream.range(90, 100).mapToObj(price -> new Level(price, 1)).toList();
        assertTrue(accept(depth(2, shifted, bids)).isEmpty());
        var next = new Key(account, UUID.randomUUID());
        orders.submit(new LimitOrder(next, "005930", DAY, Side.BUY, 100, 1));
        assertTrue(accept(depth(3, asks, bids)).isEmpty());
        assertTrue(accept(depth(4, List.of(new Level(101, 1)), bids)).isEmpty());
        assertEquals(State.FILLED, accept(depth(5, asks, bids)).getFirst().state());
    }

    @Test void sellSweepsEligibleBidsAndCancelRetainsProceeds() {
        at(OPEN);
        orders.submit(new LimitOrder(key, "005930", DAY, Side.SELL, 100, 8));
        var partial = accept(depth(1, List.of(new Level(103, 10)),
                List.of(new Level(102, 1), new Level(100, 2), new Level(99, 9)))).getFirst();
        assertEquals(State.PARTIALLY_FILLED, partial.state());
        assertEquals(5, partial.remainingQuantity());
        assertEquals(1302, orders.balance(account).cash());
        assertEquals(new Position(7, 5, BigDecimal.valueOf(95)), orders.balance(account).position("005930"));
        assertEquals(partial.executions(), orders.cancel(key).executions());
        assertEquals(new Position(7, 0, BigDecimal.valueOf(95)), orders.balance(account).position("005930"));
        assertEquals(1302, orders.balance(account).cash());
    }

    @Test void unknownAccountCannotTradeAndSeedingCannotOverwriteAnOpenOrder() {
        at(OPEN);
        var missing = new VirtualAccount(UUID.randomUUID());
        var unknown = new LimitOrder(new Key(missing, UUID.randomUUID()), "005930", DAY, Side.BUY, 1, 1);
        assertThrows(java.util.NoSuchElementException.class, () -> orders.submit(unknown));
        assertThrows(java.util.NoSuchElementException.class, () -> orders.balance(missing));
        orders.submit(buy);
        assertThrows(IllegalStateException.class, () -> orders.seed(start(account)));
        assertEquals(0, orders.balance(account).availableCash());
    }

    @Test void buyFillsOnceAtBetterAskAndRetriesReturnTheSameReceipt() {
        at(OPEN);
        assertEquals(State.OPEN, orders.submit(buy).state());
        at(OPEN.plusSeconds(2));
        assertTrue(accept(book(1, 101, 99)).isEmpty());
        var receipt = accept(book(2, 99, 98)).getFirst();
        assertEquals(new Fill(99, 10, OPEN.plusSeconds(2)), receipt.executions().getFirst().fill());
        assertEquals(State.FILLED, receipt.state());
        var balance = orders.balance(account);
        assertEquals(10, balance.availableCash());
        assertEquals(0, balance.reservedCash());
        assertEquals(new Position(20, 0, BigDecimal.valueOf(97)), balance.position("005930"));
        assertTrue(accept(book(2, 99, 98)).isEmpty());
        assertTrue(accept(book(2, 98, 97)).isEmpty());
        assertEquals(receipt, orders.submit(buy));
        assertEquals(balance, orders.balance(account));
        assertThrows(IllegalStateException.class, () -> orders.cancel(key));
        assertThrows(IllegalArgumentException.class, () ->
                orders.submit(new LimitOrder(key, "005930", DAY, Side.BUY, 99, 10)));
    }

    @Test void sellAtLimitAndCanceledOrdersAreIsolatedByVirtualAccount() {
        at(OPEN);
        var otherAccount = new VirtualAccount(UUID.randomUUID());
        orders.seed(start(otherAccount));
        var other = new Key(otherAccount, key.clientOrderId());
        orders.submit(new LimitOrder(key, "005930", DAY, Side.SELL, 100, 3));
        orders.submit(new LimitOrder(other, "005930", DAY, Side.SELL, 100, 3));
        at(OPEN.plusSeconds(2));
        assertTrue(accept(book(1, 101, 99)).isEmpty());
        assertEquals(new Fill(100, 3, OPEN.plusSeconds(2)),
                accept(book(2, 102, 100)).getFirst().executions().getFirst().fill());
        assertEquals(1_300, orders.balance(account).availableCash());
        assertEquals(new Position(7, 0, BigDecimal.valueOf(95)), orders.balance(account).position("005930"));
        assertEquals(7, orders.balance(otherAccount).position("005930").sellableQuantity());
        assertEquals(State.OPEN, orders.find(other).orElseThrow().state());
        assertEquals(State.CANCELED, orders.cancel(other).state());
        assertEquals(start(otherAccount), orders.balance(otherAccount));
        assertTrue(orders.onBook(otherAccount, lease, book(2, 102, 101)).isEmpty());
    }

    @Test void sellGetsBetterBidAndBuyAtLimitUsesAsk() {
        at(OPEN);
        var sellKey = new Key(account, UUID.randomUUID());
        orders.submit(new LimitOrder(sellKey, "005930", DAY, Side.SELL, 100, 2));
        orders.submit(buy);
        at(OPEN.plusSeconds(2));
        assertEquals(new Fill(101, 2, OPEN.plusSeconds(1)),
                accept(book(1, 102, 101)).getFirst().executions().getFirst().fill());
        assertEquals(new Fill(100, 10, OPEN.plusSeconds(2)),
                accept(book(2, 100, 99)).getFirst().executions().getFirst().fill());
    }

    @Test void rejectStaleFutureAndReorderedBooksButAllowChangesWithoutTrades() {
        at(OPEN);
        orders.submit(buy);
        at(OPEN.plusSeconds(6).plusMillis(500));
        assertTrue(accept(book(1, 100, 99)).isEmpty());
        assertTrue(accept(book(7, 100, 99)).isEmpty());
        var received = OPEN.plusSeconds(6).plusMillis(100);
        assertTrue(accept(new MarketEvent.Book(BOOKS, 1, received, LIVE, book(6, 101, 99).book())).isEmpty());
        assertTrue(accept(new MarketEvent.Book(BOOKS, 1, received, LIVE, book(5, 100, 99).book())).isEmpty());
        assertTrue(accept(book(6, 100, 99)).isEmpty());
        assertEquals(1, accept(new MarketEvent.Book(BOOKS, 1, received, LIVE, book(6, 100, 99).book())).size());
    }

    @Test void delayedBookInAcceptanceSecondCannotFillRetroactively() {
        at(OPEN.plusSeconds(1).plusMillis(500));
        orders.submit(buy);
        at(OPEN.plusSeconds(2));
        var past = book(1, 99, 98);
        assertTrue(accept(new MarketEvent.Book(BOOKS, 1, OPEN.plusSeconds(2), LIVE, past.book())).isEmpty());
        assertEquals(1, accept(book(2, 100, 99)).size());
    }

    @Test void emptyLockedCrossedOrZeroQuantityBooksCannotFill() {
        at(OPEN);
        orders.submit(buy);
        at(OPEN.plusSeconds(1));
        assertTrue(accept(book(1, 0, 98)).isEmpty());
        assertTrue(accept(book(1, 100, 0)).isEmpty());
        assertTrue(accept(book(1, 100, 100)).isEmpty());
        assertTrue(accept(book(1, 99, 100)).isEmpty());
        assertTrue(accept(book(BOOKS, 1, 1, new Level(100, 0), new Level(99, 1), LIVE)).isEmpty());
        assertTrue(accept(book(BOOKS, 1, 1, new Level(100, 1), new Level(99, 0), LIVE)).isEmpty());
        assertEquals(State.OPEN, orders.find(key).orElseThrow().state());
    }

    @Test void otherSourcesAndSymbolsCannotFill() {
        at(OPEN);
        orders.submit(buy);
        at(OPEN.plusSeconds(1));
        assertTrue(orders.onBook(account, new TestLease(TRADES), book(1, 100, 99)).isEmpty());
        for (var another : List.of(new SubscriptionKey(43L, SAMSUNG, Channel.BOOK),
                new SubscriptionKey(42L, SAMSUNG, Channel.BOOK, Source.REPLAY))) {
            assertTrue(accept(book(another, 1, 1, new Level(100, 1), new Level(99, 1), LIVE)).isEmpty());
        }
        for (var market : List.of(new MarketKey("005930", Venue.INTEGRATED, DAY),
                new MarketKey("005930", Venue.NXT, DAY), new MarketKey("000660", Venue.KRX, DAY),
                new MarketKey("005930", Venue.KRX, DAY.minusDays(1)))) {
            var source = new SubscriptionKey(42L, market, Channel.BOOK);
            assertTrue(orders.onBook(account, new TestLease(source),
                    book(source, 1, 1, new Level(100, 1), new Level(99, 1), LIVE)).isEmpty());
        }
        assertEquals(State.OPEN, orders.find(key).orElseThrow().state());
    }

    @Test void requireBothReadyAtArrivalAndStillCurrentAtConsumption() {
        at(OPEN);
        orders.submit(buy);
        at(OPEN.plusSeconds(1));
        for (var status : List.of(
                new Status(Connection.CONNECTED, MarketPhase.REGULAR, Freshness.RECOVERING, false),
                new Status(Connection.CONNECTED, MarketPhase.REGULAR, Freshness.FRESH, false),
                new Status(Connection.CONNECTED, MarketPhase.HALTED, Freshness.FRESH, false))) {
            assertTrue(accept(book(BOOKS, 1, 1, new Level(100, 1), new Level(99, 1), status)).isEmpty());
        }
        assertTrue(accept(book(BOOKS, 2, 1, new Level(100, 1), new Level(99, 1), LIVE)).isEmpty());
        lease.ready = false;
        assertTrue(accept(book(1, 100, 99)).isEmpty());
        lease.ready = true;
        lease.close();
        assertTrue(accept(book(1, 100, 99)).isEmpty());
        assertEquals(State.OPEN, orders.find(key).orElseThrow().state());
    }
}
