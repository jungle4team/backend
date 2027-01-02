package com.stock.api.order.mock;

import com.stock.api.kis.ReplayMarketProvider;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.recovery.MarketRecovery.Policy;
import com.stock.api.market.stream.*;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MockReplayTest {
    private final String token = UUID.randomUUID().toString();
    private final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    private final Balance initial = new Balance(account, 1_000_000, 0, Map.of());
    private final Key key = new Key(account, UUID.randomUUID());

    @Test void orderOwnsLeasesUntilFillOrCancelAndRejectsWrongScope() throws Exception {
        var provider = mock(MarketDataProvider.class);
        var clock = mock(Clock.class);
        when(provider.clock()).thenReturn(clock);
        when(clock.instant()).thenReturn(OPEN);
        when(provider.source()).thenReturn(MarketDataProvider.Source.LIVE);
        var books = new SubscriptionKey(42L, SAMSUNG, Channel.BOOK);
        var trades = new TestLease(TRADES);
        var lease = new TestLease(books);
        when(provider.acquire(TRADES)).thenReturn(trades);
        when(provider.acquire(books)).thenReturn(lease);
        try (var server = new MockOrderServer(0, token, provider, 42L, initial);
             var client = new MockOrderClient(server.port(), token)) {
            var order = new LimitOrder(key, "005930", DAY, Side.BUY, 101, 2);
            client.submit(order);
            client.submit(order);
            verify(provider).acquire(books);
            assertTrue(lease.isCurrent(1));
            when(clock.instant()).thenReturn(OPEN.plusSeconds(1));
            var book = new OrderBook("005930", LocalTime.of(9, 0, 1),
                    Collections.nCopies(10, new OrderBook.Level(100, 10)),
                    Collections.nCopies(10, new OrderBook.Level(99, 10)),
                    100, 100, 0, 0, 0, "0", "2", LIVE.phase());
            var wrong = new SubscriptionKey(43L, SAMSUNG, Channel.BOOK);
            assertTrue(server.onBook(new MarketEvent.Book(wrong, 1, clock.instant(), LIVE, book)).isEmpty());
            var event = new MarketEvent.Book(books, 1, clock.instant(), LIVE, book);
            assertEquals(1, server.onBook(event).size());
            assertTrue(server.onBook(event).isEmpty());
            assertFalse(lease.isCurrent(1));
            assertFalse(trades.isCurrent(1));
            var receipt = client.find(key).orElseThrow();
            assertEquals(State.FILLED, receipt.state());
            assertEquals(100, receipt.executions().getFirst().fill().price());
            assertEquals(999800, client.balance(account).availableCash());
            var next = new TestLease(books);
            when(provider.acquire(books)).thenReturn(next);
            when(provider.acquire(TRADES)).thenReturn(new TestLease(TRADES));
            var another = new Key(account, UUID.randomUUID());
            client.submit(new LimitOrder(another, "005930", DAY, Side.BUY, 90, 1));
            client.cancel(another);
            assertFalse(next.isCurrent(1));
        }
    }

    @Test void partialReceiptCrossesHttpAndWatchesSurviveUntilCancelOrCompletion() throws Exception {
        var provider = mock(MarketDataProvider.class);
        var clock = mock(Clock.class);
        when(provider.clock()).thenReturn(clock);
        when(provider.source()).thenReturn(MarketDataProvider.Source.LIVE);
        var books = new SubscriptionKey(42L, SAMSUNG, Channel.BOOK);
        var trades = new TestLease(TRADES);
        var lease = new TestLease(books);
        var trades2 = new TestLease(TRADES);
        var lease2 = new TestLease(books);
        when(provider.acquire(TRADES)).thenReturn(trades, trades2);
        when(provider.acquire(books)).thenReturn(lease, lease2);
        try (var server = new MockOrderServer(0, token, provider, 42L, initial);
             var client = new MockOrderClient(server.port(), token)) {
            when(clock.instant()).thenReturn(OPEN);
            var order = new LimitOrder(key, "005930", DAY, Side.BUY, 101, 4);
            client.submit(order);
            when(clock.instant()).thenReturn(OPEN.plusSeconds(1));
            server.onBook(snapshot(books, 1, 1));
            var partial = client.find(key).orElseThrow();
            assertEquals(State.PARTIALLY_FILLED, partial.state());
            assertEquals(1, partial.filledQuantity());
            assertEquals(3, partial.remainingQuantity());
            assertEquals(303, client.balance(account).reservedCash());
            assertEquals(partial, client.submit(order));
            assertTrue(lease.isCurrent(1) && trades.isCurrent(1));

            when(clock.instant()).thenReturn(OPEN.plusSeconds(2));
            server.onBook(snapshot(books, 2, 4));
            var full = client.find(key).orElseThrow();
            assertTrue(full.advances(partial));
            assertEquals(State.FILLED, full.state());
            assertEquals(2, full.executions().size());
            assertEquals(999600, client.balance(account).availableCash());
            assertFalse(lease.isCurrent(1));
            assertFalse(trades.isCurrent(1));

            var next = new Key(account, UUID.randomUUID());
            client.submit(new LimitOrder(next, "005930", DAY, Side.BUY, 101, 10));
            when(clock.instant()).thenReturn(OPEN.plusSeconds(3));
            assertTrue(server.onBook(snapshot(books, 3, 4)).isEmpty());
            when(clock.instant()).thenReturn(OPEN.plusSeconds(4));
            server.onBook(snapshot(books, 4, 5));
            var canceled = client.cancel(next);
            assertEquals(1, canceled.filledQuantity());
            assertEquals(State.CANCELED, canceled.state());
            assertEquals(canceled, client.find(next).orElseThrow());
            assertEquals(999500, client.balance(account).availableCash());
            assertFalse(lease2.isCurrent(1));
            assertFalse(trades2.isCurrent(1));
        }
    }

    private MarketEvent.Book snapshot(SubscriptionKey books, int second, long askSize) {
        var asks = new ArrayList<OrderBook.Level>();
        var bids = new ArrayList<OrderBook.Level>();
        for (int i = 0; i < 10; i++) {
            asks.add(new OrderBook.Level(100 + 2L * i, i == 0 ? askSize : 1));
            bids.add(new OrderBook.Level(99 - i, 1));
        }
        var book = new OrderBook("005930", LocalTime.of(9, 0, second), asks, bids,
                askSize + 9, 10, 0, 0, 0, "0", "2", LIVE.phase());
        return new MarketEvent.Book(books, 1, OPEN.plusSeconds(second), LIVE, book);
    }

    @Test @EnabledIfEnvironmentVariable(named="KIS_DEMO_TAPE", matches=".+")
    void tabCanCloseWhileOrderCompletesOnRecordedFeed() throws Exception {
        var target = new AtomicReference<MockOrderServer>();
        try (var replay = new ReplayMarketProvider(Path.of(System.getenv("KIS_DEMO_TAPE")), 42L,
                new Policy(5000, 10000, 90000, 12000), e -> {
                    if (e instanceof MarketEvent.Book book) target.get().onBook(book);
                });
             var server = new MockOrderServer(0, token, replay, 42L, initial);
             var client = new MockOrderClient(server.port(), token)) {
            target.set(server);
            var tab = replay.acquire(new SubscriptionKey(42L, SAMSUNG, Channel.BOOK, replay.source()));
            client.submit(new LimitOrder(key, "005930", DAY, Side.BUY, 183400, 1));
            tab.close();
            replay.advance(Duration.ofSeconds(2));
            var receipt = client.find(key).orElseThrow();
            assertEquals(new Fill(183300, 1, DAY.atTime(13, 41, 35).atZone(KST).toInstant()),
                    receipt.executions().getFirst().fill());
            assertEquals(816700, client.balance(account).availableCash());
        }
    }
}
