package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.recovery.MarketRecovery.Policy;
import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import com.stock.api.order.mock.InMemoryMockOrders;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.market.stream.MarketDataProvider.Source.*;
import static com.stock.api.market.stream.MarketFixture.DAY;
import static com.stock.api.market.stream.MarketFixture.KST;
import static com.stock.api.market.stream.MarketFixture.OPEN;
import static com.stock.api.market.stream.MarketFixture.SAMSUNG;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketDataProviderTest {
    private static final Policy POLICY = new Policy(5000, 10000, 90000, 12000);
    private static final SubscriptionKey TRADES = new SubscriptionKey(1L, SAMSUNG, Channel.TRADE, REPLAY);
    private static final SubscriptionKey BOOKS = new SubscriptionKey(1L, SAMSUNG, Channel.BOOK, REPLAY);
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temp;

    private Path tape(String... rows) throws Exception {
        return Files.write(temp.resolve("demo.jsonl"), List.of(rows));
    }

    private String row(int seconds, long gen, Venue venue, String symbol, boolean trade, long volume) {
        String[] f = new String[trade ? 47 : 63];
        Arrays.fill(f, "0");
        f[0] = symbol;
        var at = OPEN.plusSeconds(seconds);
        f[1] = at.atZone(KST).format(java.time.format.DateTimeFormatter.ofPattern("HHmmss"));
        if (trade) {
            f[2] = "100"; f[12] = "1"; f[13] = Long.toString(volume);
            f[33] = "20261224"; f[34] = "20"; f[35] = "N"; f[46] = "2";
        } else {
            f[3] = "101"; f[13] = "99"; f[23] = "10"; f[33] = "10";
            f[53] = Long.toString(volume); f[62] = "2";
        }
        return JSON.writeValueAsString(Map.of("at", at.toString(), "gen", gen, "venue", venue,
                "type", trade ? "trade" : "book", "fields", f));
    }

    private String trade(int seconds, long gen, long volume) {
        return row(seconds, gen, Venue.KRX, "005930", true, volume);
    }

    @Test void scopedLeasesUseRecordedDayAndInvalidateOldGeneration() throws Exception {
        var events = new ArrayList<Object>();
        var path = tape(row(0, 1, Venue.KRX, "005930", false, 9), trade(1, 1, 10),
                row(1, 1, Venue.NXT, "005930", true, 10),
                row(1, 1, Venue.KRX, "000660", true, 10), trade(2, 2, 11), trade(3, 2, 12));
        try (var replay = new ReplayMarketProvider(path, 1, POLICY, events::add)) {
            assertEquals(REPLAY, replay.source());
            assertEquals(DAY, LocalDate.now(replay.clock()));
            assertThrows(IllegalArgumentException.class, () -> replay.acquire(
                    new SubscriptionKey(1L, SAMSUNG, Channel.TRADE, LIVE)));
            assertThrows(IllegalArgumentException.class, () -> replay.acquire(
                    new SubscriptionKey(2L, SAMSUNG, Channel.TRADE, REPLAY)));
            var utc = replay.clock().withZone(ZoneOffset.UTC);
            var one = replay.acquire(TRADES);
            var two = replay.acquire(TRADES);
            replay.acquire(BOOKS);
            one.close();
            replay.advance(Duration.ofSeconds(1));
            assertEquals(OPEN.plusSeconds(1), utc.instant());
            assertEquals(2, events.size());
            assertInstanceOf(MarketEvent.Book.class, events.getFirst());
            var event = assertInstanceOf(MarketEvent.Trade.class, events.getLast());
            assertEquals(REPLAY, event.source());
            assertTrue(event.status().canEvaluate());
            assertFalse(one.isCurrent(1));
            assertTrue(two.canEvaluate(1));
            replay.advance(Duration.ofSeconds(1));
            assertFalse(two.isCurrent(1));
            assertFalse(two.canEvaluate(2));
            two.close();
            replay.advance(Duration.ofMinutes(10));
            assertTrue(replay.finished());
            assertEquals(3, events.size());
            assertEquals(OPEN.plusSeconds(3), utc.instant());
        }
    }

    @Test void venueSwitchKeepsIndependentVolumesAndLateRowsCannotFill() throws Exception {
        var path = tape(row(0, 1, Venue.KRX, "005930", false, 9), trade(1, 1, 10),
                row(1, 1, Venue.NXT, "005930", true, 501),
                row(1, 1, Venue.INTEGRATED, "005930", true, 880),
                row(1, 1, Venue.KRX, "000660", true, 99), trade(2, 1, 9), trade(2, 1, 11));
        var events = new ArrayList<MarketEvent.Trade>();
        try (var replay = new ReplayMarketProvider(path, 1, POLICY, e -> events.add((MarketEvent.Trade)e))) {
            for (var venue : Venue.values()) {
                replay.acquire(new SubscriptionKey(1L, new MarketKey("005930", venue, DAY), Channel.TRADE, REPLAY));
            }
            replay.acquire(new SubscriptionKey(1L, new MarketKey("000660", Venue.KRX, DAY), Channel.TRADE, REPLAY));
            replay.advance(Duration.ofSeconds(2));
            assertEquals(List.of(10L, 501L, 880L, 99L, 9L, 11L),
                    events.stream().map(e -> e.tick().cumulativeVolume()).toList());
            assertFalse(events.get(4).status().canEvaluate());
            assertEquals(com.stock.api.market.recovery.MarketRecovery.Freshness.FRESH,
                    events.getLast().status().freshness());
            assertFalse(events.getLast().status().canEvaluate(), "A trade-only chart must not authorize orders");
        }
    }

    @Test void startingAtRecordedTimeDoesNotLeakEarlierTradesOrFutureFrames() throws Exception {
        Path path = tape(trade(0, 1, 1), trade(1, 1, 2), trade(30, 1, 3));
        var got = new CountDownLatch(1);
        var events = new ArrayList<Object>();
        try (var replay = new ReplayMarketProvider(path, 1, POLICY, event -> {
            events.add(event);
            got.countDown();
        }, LocalTime.of(9, 0, 1))) {
            replay.acquire(TRADES);
            assertFalse(replay.playing());
            assertThrows(IllegalArgumentException.class, () -> replay.play(0));
            replay.play(5);
            assertTrue(got.await(2, TimeUnit.SECONDS));
            replay.pause();
            assertFalse(replay.playing());
            assertEquals(1, events.size());
            assertEquals(OPEN.plusSeconds(1), ((MarketEvent) events.getFirst()).receivedAt());
            replay.play(2);
            replay.pause();
            replay.play(1);
            replay.pause();
            replay.advance(Duration.ofSeconds(30));
            assertEquals(2, events.size());
        }
    }

    @Test void malformedOrBackwardTapeStopsWithoutFallback() throws Exception {
        var path = tape(trade(1, 1, 10), trade(0, 1, 11));
        try (var replay = new ReplayMarketProvider(path, 1, POLICY, ignored -> {})) {
            var lease = replay.acquire(TRADES);
            assertThrows(IllegalArgumentException.class, () -> replay.advance(Duration.ZERO));
            assertNotNull(replay.failure());
            assertFalse(lease.isCurrent(1));
            assertThrows(IllegalStateException.class, () -> replay.play(1));
        }
    }

    @Test void offlineLimitOrderWaitsForBookAndUsesAskInsteadOfLastTrade() throws Exception {
        var events = new ArrayList<Object>();
        var path = tape(row(0, 1, Venue.KRX, "005930", false, 9), trade(1, 1, 10),
                trade(2, 1, 11), row(3, 1, Venue.KRX, "005930", false, 11), trade(4, 1, 12));
        try (var replay = new ReplayMarketProvider(path, 1, POLICY, events::add)) {
            replay.acquire(TRADES);
            var lease = replay.acquire(BOOKS);
            replay.advance(Duration.ofSeconds(1));
            var orders = new InMemoryMockOrders(replay.clock(), Duration.ofSeconds(5));
            var account = new VirtualAccount(UUID.randomUUID());
            orders.seed(new Balance(account, 1_000_000, 0, Map.of()));
            var key = new Key(account, UUID.randomUUID());
            var lower = new Key(account, UUID.randomUUID());
            orders.submit(new LimitOrder(key, "005930", DAY, Side.BUY, 102, 3));
            orders.submit(new LimitOrder(lower, "005930", DAY, Side.BUY, 100, 3));
            assertTrue(orders.onBook(account, lease, (MarketEvent.Book) events.getFirst()).isEmpty());
            replay.advance(Duration.ofSeconds(1));
            assertEquals(100, ((MarketEvent.Trade) events.getLast()).tick().price());
            assertEquals(State.OPEN, orders.find(key).orElseThrow().state());
            replay.advance(Duration.ofSeconds(1));
            var fill = orders.onBook(account, lease, (MarketEvent.Book) events.getLast()).getFirst();
            assertEquals(new Fill(101, 3, OPEN.plusSeconds(3)), fill.executions().getFirst().fill());
            assertEquals(State.OPEN, orders.find(lower).orElseThrow().state());
        }
    }

    @Test @EnabledIfEnvironmentVariable(named="KIS_DEMO_TAPE", matches=".+")
    void december24ConvertedTape() throws Exception {
        int[] counts = new int[2];
        var events = new ArrayList<MarketEvent.Book>();
        try (var replay = new ReplayMarketProvider(Path.of(System.getenv("KIS_DEMO_TAPE")), 1, POLICY, event -> {
            if (event instanceof MarketEvent.Trade) {
                counts[0]++;
            } else if (event instanceof MarketEvent.Book book) {
                assertEquals(10, book.book().asks().size());
                counts[1]++;
                if (counts[1] <= 10) events.add(book);
            }
        })) {
            replay.acquire(TRADES);
            var lease = replay.acquire(BOOKS);
            var orders = new InMemoryMockOrders(replay.clock(), Duration.ofSeconds(5));
            var account = new VirtualAccount(UUID.randomUUID());
            orders.seed(new Balance(account, 1_000_000, 0, Map.of()));
            var key = new Key(account, UUID.randomUUID());
            orders.submit(new LimitOrder(key, "005930", DAY, Side.BUY, 183400, 1));
            replay.advance(Duration.ofSeconds(2));
            for (var event : events) orders.onBook(account, lease, event);
            assertEquals(new Fill(183300, 1, DAY.atTime(13, 41, 35).atZone(KST).toInstant()),
                    orders.find(key).orElseThrow().executions().getFirst().fill());
            replay.advance(Duration.ofHours(2));
            assertTrue(replay.finished());
            assertNull(replay.failure());
            assertEquals(56118, counts[0]);
            assertEquals(26919, counts[1]);
        }
    }

    @Test void chartUsesThreeReplayTradesAndOnlyRetainsThePreviousBookUntilSwitch() throws Exception {
        var events = new ArrayList<MarketEvent>();
        var path = tape(row(0, 1, Venue.KRX, "005930", false, 9),
                row(0, 1, Venue.NXT, "005930", false, 10),
                trade(1, 1, 10), row(1, 1, Venue.NXT, "005930", true, 11),
                row(1, 1, Venue.INTEGRATED, "005930", true, 21),
                row(2, 1, Venue.KRX, "005930", false, 10),
                row(3, 1, Venue.NXT, "005930", false, 11),
                row(4, 1, Venue.KRX, "005930", false, 10),
                trade(5, 1, 11), trade(30, 1, 12));
        try (var replay = new ReplayMarketProvider(path, 1, POLICY, e -> events.add((MarketEvent) e));
             var chart = replay.openChart(SAMSUNG)) {
            replay.advance(Duration.ofSeconds(1));
            assertEquals(4, events.size());
            assertEquals(BOOKS, chart.view().book().orElseThrow().key());
            assertTrue(events.stream().filter(MarketEvent.Trade.class::isInstance)
                    .map(MarketEvent.Trade.class::cast).allMatch(chart::accepts));
            assertEquals(KisChartSubscription.BookState.WAITING, chart.select(Venue.NXT).state());
            replay.advance(Duration.ofSeconds(1));
            assertEquals(BOOKS, events.getLast().key());
            assertTrue(chart.view().book().isEmpty());
            replay.advance(Duration.ofSeconds(3));
            assertEquals(Venue.NXT, chart.view().book().orElseThrow().key().market().venue());
            assertEquals(7, events.size());
            assertEquals(TRADES, events.getLast().key());
            assertFalse(events.getLast().status().canEvaluate());
            chart.select(Venue.INTEGRATED);
            replay.advance(Duration.ofSeconds(13));
            assertEquals(KisChartSubscription.BookState.TIMED_OUT, chart.view().state());
        }
    }
}
