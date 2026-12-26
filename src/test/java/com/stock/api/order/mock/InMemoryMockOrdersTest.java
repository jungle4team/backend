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
        return book(BOOKS, 1, second, new Level(ask, 1), new Level(bid, 1), LIVE);
    }

    private MarketEvent.Book book(SubscriptionKey source, long generation, long second,
                                  Level ask, Level bid, Status status) {
        var time = OPEN.plusSeconds(second).atZone(KST).toLocalTime();
        var book = new OrderBook(source.market().symbol(), time, Collections.nCopies(10, ask),
                Collections.nCopies(10, bid), ask.quantity(), bid.quantity(), 0, 0, 123, "0", "2", status.phase());
        return new MarketEvent.Book(source, generation, OPEN.plusSeconds(second), status, book);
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
