package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.recovery.MarketRecovery.Policy;
import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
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

    @Test void sharesLiveConnectionAndRejectsReplayWithoutMakingNetworkCalls() {
        var opener = mock(KisMarketProvider.SessionOpener.class);
        var socket = mock(KisMarketSession.class);
        when(opener.open(eq("005930"), any())).thenReturn(socket);
        try (MarketDataProvider provider = new KisMarketProvider(1, opener, ignored -> {})) {
            var today = new MarketKey("005930", Venue.KRX, LocalDate.now(provider.clock()));
            assertThrows(IllegalArgumentException.class, () -> provider.acquire(
                    new SubscriptionKey(1L, today, Channel.TRADE, REPLAY)));
            verifyNoInteractions(opener);
            var trade = provider.acquire(new SubscriptionKey(1L, today, Channel.TRADE));
            var book = provider.acquire(new SubscriptionKey(1L, today, Channel.BOOK));
            verify(opener, times(1)).open(eq("005930"), any());
            trade.close();
            trade.close();
            verify(socket, never()).close();
            book.close();
            verify(socket).close();
        }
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
            assertTrue(events.getLast().status().canEvaluate());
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
}
