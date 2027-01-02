package com.stock.api.kis;

import com.stock.api.market.stream.LiveMarketHealth;
import com.stock.api.auth.KisAccountResolver;
import com.stock.api.market.stream.ChartSubscription.BookState;
import com.stock.api.market.candle.CandleStore;
import com.stock.api.market.candle.CandleTimeline;
import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.*;
import com.stock.api.market.stream.*;
import com.stock.api.market.subscription.MarketGap;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.time.Duration;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KisMarketProviderTest {
    private final KisMarketClient client = mock(KisMarketClient.class);
    private final AtomicLong ms = new AtomicLong();
    private final List<Object> received = new ArrayList<>();
    private final Queue<String> sent = new ArrayDeque<>();
    private final List<WebSocket.Listener> peers = new ArrayList<>();
    private final List<WebSocket> sockets = new ArrayList<>();
    private final SubscriptionKey second = new SubscriptionKey(42L,
            new MarketKey("000660", MarketKey.Venue.KRX, DAY), Channel.TRADE);
    private final ReplayClock clock = new ReplayClock(OPEN.plusSeconds(2));
    private CompletableFuture<String> access = CompletableFuture.completedFuture("token");
    private KisMarketProvider feed = provider(4);

    private KisMarketProvider provider(int capacity) {
        return provider(capacity, 5000);
    }

    private KisMarketProvider provider(int capacity, long quietMs) {
        return new KisMarketProvider(client, 42, "key", "secret",
            new Policy(quietMs, 10000, 90000, 12000), () -> access,
            received::add, capacity, clock, ms::get, false);
    }

    @BeforeEach void setup() {
        when(client.approval(any(), any())).thenReturn(CompletableFuture.completedFuture("test"));
        when(client.snapshot(any(), any(), any(), any())).thenAnswer(i -> CompletableFuture.completedFuture(100L));
        when(client.bookSnapshot(any(), any(), any(), any())).thenAnswer(i -> CompletableFuture.completedFuture(null));
        when(client.connect(any())).thenAnswer(i -> {
            var peer = i.getArgument(0, WebSocket.Listener.class);
            var socket = mock(WebSocket.class);
            when(socket.sendText(anyString(), eq(true))).thenAnswer(call -> {
                sent.add(call.getArgument(0));
                return CompletableFuture.completedFuture(socket);
            });
            peers.add(peer);
            sockets.add(socket);
            peer.onOpen(socket);
            return CompletableFuture.completedFuture(socket);
        });
    }

    @AfterEach void close() { feed.close(); }

    private String ack(String symbol, boolean subscribe) {
        ms.addAndGet(350);
        feed.tick();
        var json = new ObjectMapper().readTree(sent.remove());
        assertEquals(subscribe ? "1" : "2", json.at("/header/tr_type").asString());
        assertEquals(symbol, json.at("/body/input/tr_key").asString());
        var tr = json.at("/body/input/tr_id").asString();
        peers.getLast().onText(sockets.getLast(), """
                {"header":{"tr_id":"%s","tr_key":"%s"},"body":{"rt_cd":"0","msg_cd":"%s"}}
                """.formatted(tr, symbol, subscribe ? "OPSP0000" : "OPSP0001"), true);
        feed.tick();
        return tr;
    }

    private void pair(String symbol, boolean subscribe) {
        ack(symbol, subscribe);
        ack(symbol, subscribe);
    }

    private String frame(String symbol, boolean trade, long volume) {
        var row = new String[trade ? 47 : 63];
        Arrays.fill(row, "0");
        row[0] = symbol;
        row[1] = "090001";
        if (trade) {
            row[2] = "100"; row[12] = "1"; row[13] = Long.toString(volume);
            row[33] = "20261224"; row[34] = "20"; row[35] = "N";
        } else {
            row[3] = "101"; row[13] = "99"; row[23] = "1"; row[33] = "1";
        }
        row[row.length - 1] = "2";
        return "0|" + (trade ? "H0STCNT0" : "H0STASP0") + "|001|" + String.join("^", row);
    }

    private void send(String symbol, boolean trade, long volume) {
        peers.getLast().onText(sockets.getLast(), frame(symbol, trade, volume), true);
    }

    @Test void sharedSocketAgesByExchangeTimeAndKeepsOtherSymbolsIndependent() {
        var lease = feed.acquire(TRADES);
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.acquire(second);
        feed.tick();
        pair("005930", true);
        ack("000660", true);

        clock.advanceTo(OPEN.plusSeconds(6));
        send("005930", true, 101);
        send("005930", false, 0);
        var first = (MarketEvent.Trade) received.getFirst();
        assertFalse(lease.canEvaluate(first.generation()), "both quotes are already five seconds old");
        assertFalse(((MarketEvent.Book) received.getLast()).status().canEvaluate());

        var peer = peers.getLast();
        var socket = sockets.getLast();
        peer.onText(socket, frame("000660", true, 101).replace("090001", "090006"), true);
        assertFalse(lease.canEvaluate(first.generation()));
        peer.onText(socket, frame("005930", false, 0).replace("090001", "090006"), true);
        assertTrue(lease.canEvaluate(first.generation()), "one recent quote and both within channel limit");
        ms.addAndGet(5000);
        clock.advanceTo(OPEN.plusSeconds(11));
        int count = received.size();
        send("005930", true, 102);
        send("005930", false, 0);
        assertEquals(List.of(new MarketGap(TRADES, first.generation(), clock.instant())),
                received.subList(count, received.size()), "only the gap is published, never the expired quotes");
        peer.onText(socket, frame("005930", false, 0).replace("090001", "090011"), true);
        assertFalse(lease.canEvaluate(first.generation()));
        assertTrue(lease.isCurrent(first.generation()));
        verify(socket, never()).abort();
    }

    @Test void invalidBookAndZeroVolumeHaltSuspendSharedSocketEvaluation() {
        var lease = feed.acquire(TRADES);
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.tick();
        pair("005930", true);
        send("005930", true, 101);
        var first = (MarketEvent.Trade) received.getFirst();
        send("005930", false, 0);
        assertTrue(lease.canEvaluate(first.generation()));
        peers.getLast().onText(sockets.getLast(), frame("005930", false, 0).replace("^101^", "^99^"), true);
        assertFalse(lease.canEvaluate(first.generation()));
        send("005930", false, 0);
        assertTrue(lease.canEvaluate(first.generation()));

        var halt = frame("005930", true, 101).replace("^1^101^", "^0^101^").replace("^N^", "^Y^");
        int count = received.size();
        peers.getLast().onText(sockets.getLast(), halt, true);
        assertEquals(count, received.size(), "a halt notice cannot become a zero-volume candle");
        send("005930", false, 0);
        assertFalse(lease.canEvaluate(first.generation()));
    }

    @Test void sharesOneSocketAndReleasesOnlyAfterLastTabAndChannel() {
        var a = feed.acquire(TRADES);
        var b = feed.acquire(TRADES);
        var book = feed.acquire(new SubscriptionKey(42L, SAMSUNG, Channel.BOOK));
        var c = feed.acquire(second);
        assertThrows(IllegalArgumentException.class, () -> feed.acquire(
                new SubscriptionKey(42L, SAMSUNG, Channel.TRADE, MarketDataProvider.Source.REPLAY)));
        assertThrows(IllegalArgumentException.class, () -> feed.acquire(new SubscriptionKey(43L, SAMSUNG, Channel.TRADE)));
        var extra = feed.acquire(new SubscriptionKey(42L, second.market(), Channel.BOOK));
        assertThrows(IllegalStateException.class, () -> feed.acquire(new SubscriptionKey(42L,
                new MarketKey("123456", MarketKey.Venue.KRX, DAY), Channel.TRADE)));
        extra.close();
        feed.tick();
        pair("005930", true);
        assertEquals("H0STCNT0", ack("000660", true));
        assertEquals(1, peers.size());
        a.close();
        a.close();
        send("005930", true, 101);
        var first = (MarketEvent.Trade) received.getFirst();
        assertFalse(a.isCurrent(first.generation()));
        assertTrue(b.isCurrent(first.generation()));
        assertFalse(b.canEvaluate(first.generation()));
        send("005930", false, 0);
        var bookEvent = (MarketEvent.Book) received.getLast();
        assertTrue(book.canEvaluate(bookEvent.generation()));
        assertTrue(b.canEvaluate(first.generation()));
        assertFalse(book.isCurrent(first.generation()));
        send("000660", true, 101);
        assertEquals(second, ((MarketEvent.Trade) received.getLast()).key());
        assertEquals(3, received.size());
        b.close();
        book.close();
        pair("005930", false);
        send("005930", true, 102);
        assertEquals(3, received.size());
        verify(sockets.getFirst(), never()).abort();
        var next = feed.acquire(TRADES);
        assertEquals("H0STCNT0", ack("005930", true));
        send("005930", true, 101);
        assertFalse(next.isCurrent(first.generation()));
        next.close();
        c.close();
        verify(sockets.getFirst()).abort();
    }

    @Test void disconnectInvalidatesOldFramesAndRestoresBothSymbols() {
        var lease = feed.acquire(TRADES);
        feed.acquire(new SubscriptionKey(42L, SAMSUNG, Channel.BOOK));
        feed.acquire(second);
        feed.tick();
        pair("005930", true);
        assertEquals("H0STCNT0", ack("000660", true));
        send("005930", true, 101);
        long old = ((MarketEvent.Trade) received.getFirst()).generation();
        peers.getFirst().onError(sockets.getFirst(), new IllegalStateException());
        assertFalse(lease.isCurrent(old));
        assertEquals(2, received.stream().filter(MarketGap.class::isInstance).count());
        when(client.snapshot(eq(SAMSUNG), any(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(101L));
        ms.addAndGet(1000);
        feed.tick();
        pair("005930", true);
        assertEquals("H0STCNT0", ack("000660", true));
        peers.getFirst().onText(sockets.getFirst(), frame("005930", true, 102), true);
        assertEquals(3, received.size());
        send("005930", true, 102);
        send("005930", false, 0);
        var current = (MarketEvent.Trade) received.get(received.size() - 2);
        assertTrue(lease.canEvaluate(current.generation()));
        assertFalse(lease.isCurrent(old));
        send("000660", true, 101);
        assertEquals(second, ((MarketEvent.Trade) received.getLast()).key());
    }

    private void advance(long elapsedMs) {
        ms.addAndGet(elapsedMs);
        clock.advanceTo(clock.instant().plusMillis(elapsedMs));
        feed.tick();
    }

    private void currentFrame(boolean trade, long volume) {
        var time = java.time.format.DateTimeFormatter.ofPattern("HHmmss").withZone(KST).format(clock.instant());
        peers.getLast().onText(sockets.getLast(), frame("005930", trade, volume).replace("090001", time), true);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 90_000})
    void detectsForcedCloseOrSilenceAndWaitsForBothRecoveredChannels(long detectionMs, TestReporter report) {
        var trades = feed.acquire(TRADES);
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.tick();
        pair("005930", true);
        currentFrame(true, 101);
        currentFrame(false, 0);
        long old = ((MarketEvent.Trade) received.getFirst()).generation();
        assertTrue(trades.canEvaluate(old));
        var start = clock.instant();
        long origin = ms.get();
        if (detectionMs == 0) peers.getFirst().onClose(sockets.getFirst(), 1011, "fixture");
        else {
            advance(detectionMs - 1);
            verify(sockets.getFirst(), never()).abort();
            advance(1);
        }
        var gap = assertInstanceOf(MarketGap.class, received.getLast());
        assertEquals(start.plusMillis(detectionMs), gap.detectedAt());
        assertFalse(trades.isCurrent(old));
        when(client.snapshot(eq(SAMSUNG), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(101L));
        advance(999);
        assertEquals(1, peers.size());
        advance(1);
        assertEquals(2, peers.size());
        pair("005930", true);
        clock.advanceTo(clock.instant().plusMillis(700));
        long acknowledged = ms.get() - origin;
        assertEquals(detectionMs + 1700, acknowledged);
        peers.getFirst().onText(sockets.getFirst(), frame("005930", true, 102), true);
        assertSame(gap, received.getLast());
        currentFrame(true, 102);
        var restored = assertInstanceOf(MarketEvent.Trade.class, received.getLast());
        assertFalse(trades.canEvaluate(restored.generation()));
        advance(250);
        currentFrame(false, 0);
        assertTrue(trades.canEvaluate(restored.generation()));
        assertEquals(detectionMs + 1950, ms.get() - origin);
        assertEquals(start.plusMillis(detectionMs + 1950), clock.instant());
        report.publishEntry("virtualMillis", "detected=" + detectionMs + ", subscribed=" + acknowledged
                + ", ready=" + (ms.get() - origin));
    }

    @ParameterizedTest
    @ValueSource(longs = {1000, 5000})
    void heartbeatsDoNotRenewQuotesAndSparseTradesStillExpire(long quietMs) {
        feed.close();
        feed = provider(4, quietMs);
        var trades = feed.acquire(TRADES);
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.tick();
        pair("005930", true);
        currentFrame(true, 101);
        currentFrame(false, 0);
        long generation = ((MarketEvent.Trade) received.getFirst()).generation();
        var socket = sockets.getFirst();
        when(socket.sendPong(any())).thenReturn(CompletableFuture.completedFuture(socket));

        advance(quietMs - 1);
        peers.getFirst().onText(socket, "{\"header\":{\"tr_id\":\"PINGPONG\"}}", true);
        verify(socket).sendPong(any());
        assertTrue(trades.canEvaluate(generation));
        advance(1);
        assertFalse(trades.canEvaluate(generation));

        // A thinly traded stock may keep publishing valid books without a single new trade.
        for (long age = quietMs; age < 10_000; age += 1000) {
            currentFrame(false, 0);
            assertTrue(trades.canEvaluate(generation));
            advance(1000);
        }
        currentFrame(false, 0);
        assertFalse(trades.canEvaluate(generation));
        assertTrue(trades.isCurrent(generation));
        currentFrame(true, 102);
        assertTrue(trades.canEvaluate(generation));

        // An indicative auction quote cannot authorize evaluation even with both ages at zero.
        String auction = frame("005930", false, 0).replace("090001^0^", "090012^C^");
        peers.getFirst().onText(socket, auction, true);
        assertFalse(trades.canEvaluate(generation));
        assertTrue(trades.isCurrent(generation));
        verify(socket, never()).abort();
    }

    @Test void missingBookExpiresWithoutReconnectingWhileTradesContinue() {
        var trades = feed.acquire(TRADES);
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.tick();
        pair("005930", true);
        currentFrame(true, 101);
        currentFrame(false, 0);
        long generation = ((MarketEvent.Trade) received.getFirst()).generation();
        advance(9_999);
        currentFrame(true, 102);
        assertTrue(trades.canEvaluate(generation));
        advance(1);
        assertFalse(trades.canEvaluate(generation));
        assertTrue(trades.isCurrent(generation));
        advance(250);
        currentFrame(false, 0);
        assertTrue(trades.canEvaluate(generation));
        verify(sockets.getFirst(), never()).abort();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 12_000})
    void rejectedOrUnansweredSubscriptionIsRetried(long timeoutMs) {
        feed.acquire(TRADES);
        feed.tick();
        feed.tick();
        sent.remove();
        if (timeoutMs == 0) {
            peers.getFirst().onText(sockets.getFirst(), """
                    {"header":{"tr_id":"H0STCNT0"},"body":{"rt_cd":"1"}}
                    """, true);
        } else {
            advance(timeoutMs - 1);
            verify(sockets.getFirst(), never()).abort();
            advance(1);
        }
        verify(sockets.getFirst()).abort();
        long rejectedAt = ms.get();
        assertEquals(timeoutMs, rejectedAt);
        advance(999);
        assertEquals(1, peers.size());
        advance(1);
        ack("005930", true);
        clock.advanceTo(clock.instant().plusMillis(350));
        assertEquals(1350, ms.get() - rejectedAt);
        currentFrame(true, 101);
        assertEquals(Freshness.FRESH, assertInstanceOf(MarketEvent.Trade.class, received.getLast()).status().freshness());
        ms.addAndGet(90_000);
        feed.tick();
        verify(sockets.getLast()).abort();
    }

    private SubscriptionKey key(Venue venue, Channel channel) {
        return new SubscriptionKey(42L, new MarketKey("005930", venue, DAY), channel);
    }

    private void sendTrade(Venue venue, long volume) {
        sendTrade(venue, volume, "090001");
    }

    private void sendTrade(Venue venue, long volume, String time) {
        String tr = switch (venue) {
            case KRX -> "H0STCNT0";
            case NXT -> "H0NXCNT0";
            case INTEGRATED -> "H0UNCNT0";
        };
        peers.getLast().onText(sockets.getLast(), frame("005930", true, volume).replace("090001", time).replace("H0STCNT0", tr), true);
    }

    @Test void pairsOnlyMatchingSymbolAndVenueEvenBeforeBookAck() {
        var nxt = key(Venue.NXT, Channel.TRADE);
        feed.acquire(TRADES);
        feed.acquire(second);
        feed.acquire(nxt);
        feed.acquire(key(Venue.NXT, Channel.BOOK));
        feed.tick();
        ack("005930", true);
        ack("000660", true);
        ack("005930", true);
        verify(client).bookSnapshot(eq(nxt.market()), any(), any(), any());
        verify(client).bookSnapshot(any(), any(), any(), any());
        assertEquals("H0NXASP0", ack("005930", true));
        verify(client, times(3)).snapshot(any(), any(), any(), any());
    }

    @Test void delayedTokenAfterDisconnectCannotLaunchRetiredRequests() {
        var old = new CompletableFuture<String>();
        access = old;
        feed.acquire(TRADES);
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.tick();
        pair("005930", true);
        peers.getFirst().onError(sockets.getFirst(), new IllegalStateException());
        access = new CompletableFuture<>();
        ms.addAndGet(1000);
        feed.tick();
        pair("005930", true);
        old.complete("expired");
        feed.tick();
        verify(client, never()).snapshot(any(), any(), any(), any());
        verify(client, never()).bookSnapshot(any(), any(), any(), any());
        access.complete("current");
        feed.tick();
        feed.tick();
        verify(client).snapshot(eq(SAMSUNG), any(), any(), any());
        verify(client).bookSnapshot(eq(SAMSUNG), any(), any(), any());
    }

    @Test void transientBookDemandDuringPriceLookupDoesNotCauseExtraRequests() {
        var price = new CompletableFuture<Long>();
        when(client.snapshot(any(), any(), any(), any())).thenReturn(price);
        feed.acquire(TRADES);
        feed.tick();
        ack("005930", true);
        var book = feed.acquire(key(Venue.KRX, Channel.BOOK));
        ack("005930", true);
        book.close();
        ack("005930", false);
        price.complete(100L);
        sendTrade(Venue.KRX, 101);
        assertInstanceOf(MarketEvent.Trade.class, received.getLast());
        verify(client).snapshot(any(), any(), any(), any());
        verify(client, never()).bookSnapshot(any(), any(), any(), any());
    }

    @Test void reconnectRevalidatesBothAndIgnoresOldConnectionResponse() {
        var old = new CompletableFuture<Long>();
        var latest = new CompletableFuture<Long>();
        when(client.snapshot(eq(SAMSUNG), any(), any(), any())).thenReturn(old).thenReturn(latest);
        var oldBook = new CompletableFuture<Void>();
        when(client.bookSnapshot(eq(SAMSUNG), any(), any(), any())).thenReturn(oldBook)
                .thenReturn(CompletableFuture.completedFuture(null));
        feed.acquire(TRADES);
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.tick();
        pair("005930", true);
        peers.getFirst().onError(sockets.getFirst(), new IllegalStateException());
        ms.addAndGet(1000);
        feed.tick();
        pair("005930", true);
        verify(client, times(2)).snapshot(eq(SAMSUNG), any(), any(), any());
        verify(client, times(2)).bookSnapshot(eq(SAMSUNG), any(), any(), any());
        oldBook.completeExceptionally(new IllegalStateException());
        old.complete(100L);
        sendTrade(Venue.KRX, 101);
        assertFalse(received.stream().anyMatch(MarketEvent.Trade.class::isInstance));
        latest.complete(101L);
        sendTrade(Venue.KRX, 102);
        var event = assertInstanceOf(MarketEvent.Trade.class, received.getLast());
        assertEquals(102, event.tick().cumulativeVolume());
        assertFalse(event.status().canEvaluate());
    }

    @Test void replacementBookDiscardsLateValidationWithoutRetryingPrice() {
        var old = new CompletableFuture<Void>();
        var latest = new CompletableFuture<Void>();
        when(client.bookSnapshot(eq(SAMSUNG), any(), any(), any())).thenReturn(old).thenReturn(latest);
        feed.acquire(TRADES);
        var book = feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.tick();
        pair("005930", true);
        book.close();
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        ack("005930", false);
        ack("005930", true);
        old.complete(null);
        sendTrade(Venue.KRX, 101);
        assertTrue(received.isEmpty());
        latest.complete(null);
        sendTrade(Venue.KRX, 102);
        assertInstanceOf(MarketEvent.Trade.class, received.getLast());
        verify(client).snapshot(any(), any(), any(), any());
        verify(client, times(2)).bookSnapshot(eq(SAMSUNG), any(), any(), any());
    }

    @Test void addedBookGatesPendingPriceEvenWithTwoOwners() {
        var price = new CompletableFuture<Long>();
        var book = new CompletableFuture<Void>();
        when(client.snapshot(any(), any(), any(), any())).thenReturn(price);
        when(client.bookSnapshot(any(), any(), any(), any())).thenReturn(book);
        feed.acquire(TRADES);
        feed.tick();
        ack("005930", true);
        var first = feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        price.complete(100L);
        first.close();
        ack("005930", true);
        sendTrade(Venue.KRX, 101);
        assertTrue(received.isEmpty());
        book.complete(null);
        sendTrade(Venue.KRX, 102);
        assertInstanceOf(MarketEvent.Trade.class, received.getLast());
        verify(client).snapshot(any(), any(), any(), any());
        verify(client).bookSnapshot(any(), any(), any(), any());
    }

    @Test void marketSwitchReusesPriceAndDoesNotWaitForReleasedBook() {
        var book = new CompletableFuture<Void>();
        when(client.bookSnapshot(eq(SAMSUNG), any(), any(), any())).thenReturn(book);
        var chart = chart(5);
        chart.select(Venue.NXT);
        ack("005930", true);
        sendBook(Venue.NXT, true);
        ack("005930", false);
        sendTrade(Venue.KRX, 101);
        var event = assertInstanceOf(MarketEvent.Trade.class, received.getLast());
        assertEquals(TRADES, event.key());
        book.completeExceptionally(new IllegalArgumentException());
        ms.addAndGet(2000);
        feed.tick();
        sendTrade(Venue.KRX, 102);
        assertEquals(event.generation(), assertInstanceOf(MarketEvent.Trade.class, received.getLast()).generation());
        assertFalse(received.stream().anyMatch(MarketGap.class::isInstance));
        verify(client, times(3)).snapshot(any(), any(), any(), any());
        verify(client).bookSnapshot(any(), any(), any(), any());
    }

    @Test void failedBookValidationCannotRestoreTradesAndReleaseAllowsPriceOnlyRetry() {
        when(client.bookSnapshot(eq(SAMSUNG), any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalArgumentException("Wrong book")));
        feed.acquire(TRADES);
        var book = feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.acquire(second);
        feed.tick();
        pair("005930", true);
        ack("000660", true);
        sendTrade(Venue.KRX, 101);
        send("000660", true, 101);
        assertEquals(List.of(second), received.stream().filter(MarketEvent.Trade.class::isInstance)
                .map(MarketEvent.Trade.class::cast).map(MarketEvent.Trade::key).toList());
        book.close();
        ack("005930", false);
        ms.addAndGet(1000);
        feed.tick();
        verify(client, times(2)).snapshot(eq(SAMSUNG), any(), any(), any());
        verify(client).bookSnapshot(any(), any(), any(), any());
        sendTrade(Venue.KRX, 101);
        assertEquals(TRADES, assertInstanceOf(MarketEvent.Trade.class, received.getLast()).key());
        verify(sockets.getFirst(), never()).abort();
    }

    @Test void delayedNxtCheckpointDoesNotBlockOtherMarketsOrBook() {
        var nxt = key(Venue.NXT, Channel.TRADE);
        var baseline = new CompletableFuture<Long>();
        when(client.snapshot(eq(nxt.market()), any(), any(), any())).thenReturn(baseline);
        var krx = feed.acquire(TRADES);
        feed.acquire(nxt);
        feed.acquire(key(Venue.INTEGRATED, Channel.TRADE));
        var books = feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.tick();
        for (var tr : List.of("H0STCNT0","H0NXCNT0","H0UNCNT0","H0STASP0"))
            assertEquals(tr, ack("005930", true));
        verify(client, times(3)).snapshot(any(), any(), any(), any());
        for (var venue : Venue.values()) sendTrade(venue, 101);
        assertEquals(2, received.size());
        var first = (MarketEvent.Trade) received.getFirst();
        assertEquals(TRADES, first.key());
        assertEquals(Freshness.FRESH, first.status().freshness());
        assertFalse(first.status().canEvaluate());
        assertEquals(Venue.INTEGRATED, ((MarketEvent.Trade) received.getLast()).key().market().venue());
        send("005930", false, 0);
        assertTrue(krx.canEvaluate(first.generation()));
        baseline.complete(100L);
        sendTrade(Venue.NXT, 102);
        assertEquals(nxt, ((MarketEvent.Trade) received.getLast()).key());
        books.close();
        assertFalse(krx.canEvaluate(first.generation()));
        assertEquals("H0STASP0", ack("005930", false));
        sendTrade(Venue.KRX, 102);
        var after = (MarketEvent.Trade) received.getLast();
        assertEquals(first.generation(), after.generation());
        assertEquals(102, after.tick().cumulativeVolume());
        assertFalse(after.status().canEvaluate());
        verify(client, times(3)).snapshot(any(), any(), any(), any());
    }

    @Test void bookAloneReconnectsWithoutRestOrAnOrderPermission() {
        var books = feed.acquire(key(Venue.KRX, Channel.BOOK));
        feed.tick();
        assertEquals("H0STASP0", ack("005930", true));
        send("005930", false, 0);
        var book = (MarketEvent.Book) received.getFirst();
        assertTrue(books.isCurrent(book.generation()));
        assertFalse(books.canEvaluate(book.generation()));
        peers.getFirst().onError(sockets.getFirst(), new IllegalStateException());
        ms.addAndGet(1000);
        feed.tick();
        assertEquals("H0STASP0", ack("005930", true));
        send("005930", false, 0);
        assertFalse(books.isCurrent(book.generation()));
        assertEquals(2, received.size());
        verify(client, never()).snapshot(any(), any(), any(), any());
    }

    @Test void baselineFailureRetiresOnlyThatMarketAndItsLateResultIsIgnored() {
        var nxt = key(Venue.NXT, Channel.TRADE);
        var old = new CompletableFuture<Long>();
        when(client.snapshot(eq(nxt.market()), any(), any(), any())).thenThrow(new IllegalStateException())
                .thenReturn(old).thenReturn(CompletableFuture.completedFuture(200L));
        feed.acquire(TRADES);
        var retired = feed.acquire(nxt);
        feed.tick();
        ack("005930", true);
        ack("005930", true);
        sendTrade(Venue.KRX, 101);
        assertEquals(TRADES, ((MarketEvent.Trade) received.getLast()).key());
        ms.addAndGet(1000);
        feed.tick();
        retired.close();
        var fresh = feed.acquire(nxt);
        assertEquals("H0NXCNT0", ack("005930", false));
        assertEquals("H0NXCNT0", ack("005930", true));
        old.complete(999L);
        sendTrade(Venue.NXT, 201);
        var event = (MarketEvent.Trade) received.getLast();
        assertEquals(nxt, event.key());
        assertTrue(fresh.isCurrent(event.generation()));
        assertFalse(retired.isCurrent(event.generation()));
        verify(sockets.getFirst(), never()).abort();
    }

    private void sendBook(Venue venue, boolean valid) {
        sendBook(venue, valid, "090001");
    }

    private void sendBook(Venue venue, boolean valid, String time) {
        int width = switch (venue) { case KRX -> 63; case NXT -> 62; case INTEGRATED -> 66; };
        String tr = switch (venue) { case KRX -> "H0STASP0"; case NXT -> "H0NXASP0"; case INTEGRATED -> "H0UNASP0"; };
        String[] row = new String[width];
        Arrays.fill(row, "0");
        row[0] = "005930"; row[1] = time;
        row[3] = valid ? "101" : "0"; row[13] = "99"; row[23] = "10"; row[33] = "10";
        if (venue == Venue.KRX) row[62] = "2";
        peers.getLast().onText(sockets.getLast(), "0|" + tr + "|001|" + String.join("^", row), true);
    }

    private KisChartSubscription chart(int capacity) {
        feed.close();
        feed = provider(capacity);
        var chart = feed.openChart(SAMSUNG);
        feed.tick();
        for (String tr : List.of("H0STCNT0", "H0NXCNT0", "H0UNCNT0")) assertEquals(tr, ack("005930", true));
        if (capacity >= 4) {
            assertEquals("H0STASP0", ack("005930", true));
            sendBook(Venue.KRX, true);
            assertEquals(BookState.READY, chart.view().state());
        }
        return chart;
    }

    @Test void lateFirstTradeRequiresACoveringSnapshotButSilenceDoesNot() {
        try (var chart = chart(5)) {
            advance(11_000);
            currentFrame(false, 0);
            assertEquals(LiveMarketHealth.ManualStatus.READY, feed.manualLimit(SAMSUNG));
            verify(client).snapshot(eq(SAMSUNG), any(), any(), any());

            var pending = new CompletableFuture<Long>();
            when(client.snapshot(eq(SAMSUNG), any(), any(), any())).thenReturn(pending);
            send("005930", true, 105); // 12 seconds late, one share with a baseline of 100
            currentFrame(false, 0);
            assertEquals(LiveMarketHealth.ManualStatus.TRADE_UNSAFE, feed.manualLimit(SAMSUNG));
            feed.tick();
            feed.tick();
            verify(client, times(2)).snapshot(eq(SAMSUNG), any(), any(), any());
            assertEquals(LiveMarketHealth.ManualStatus.TRADE_UNSAFE, feed.manualLimit(SAMSUNG));
            pending.complete(105L);
            feed.tick();
            assertEquals(LiveMarketHealth.ManualStatus.READY, feed.manualLimit(SAMSUNG));
            assertTrue(chart.latestTick(SAMSUNG).isEmpty());
            assertFalse(feed.eligible(SAMSUNG));
            currentFrame(true, 106);
            assertTrue(feed.eligible(SAMSUNG));
        }
    }

    @Test void nxtAfterMarketNeedsItsOwnPrintAndDisablesAutomaticTrading() {
        clock.advanceTo(OPEN.plusSeconds(8 * 3600 + 2));
        var trades = key(Venue.NXT, Channel.TRADE);
        feed.acquire(trades);
        feed.acquire(key(Venue.NXT, Channel.BOOK));
        feed.tick();
        pair("005930", true);
        sendBook(Venue.NXT, true, "170001");
        assertEquals(LiveMarketHealth.ManualStatus.TRADE_UNSAFE, feed.manualLimit(trades.market()));
        String print = frame("005930", true, 101).replace("090001", "170001")
                .replace("H0STCNT0", "H0NXCNT0").replaceFirst("2$", "3");
        receive(print);
        assertEquals(LiveMarketHealth.ManualStatus.READY, feed.manualLimit(trades.market()));
        assertFalse(feed.eligible(trades.market()));
        assertEquals(LiveMarketHealth.ManualStatus.DISCONNECTED, feed.manualLimit(SAMSUNG));
        receive(print.replace("^20^N^","^20^Y^"));
        assertEquals(LiveMarketHealth.ManualStatus.TRADE_UNSAFE, feed.manualLimit(trades.market()));
    }

    @Test void manualLimitCanUseFreshBookButCannotUseHaltRecoveryOrAnOldBook() {
        var chart = chart(5);
        var ready = LiveMarketHealth.ManualStatus.READY;
        // Baseline complete, no first print yet. The automatic route stays locked.
        assertEquals(ready,feed.manualLimit(SAMSUNG));
        assertFalse(feed.eligible(SAMSUNG));
        assertNotEquals(ready,feed.manualLimit(key(Venue.INTEGRATED,Channel.TRADE).market()));
        assertNotEquals(ready,feed.manualLimit(second.market()));
        currentFrame(true,101);
        currentFrame(false,0);
        assertTrue(feed.eligible(SAMSUNG));
        advance(3000);
        assertEquals(LiveMarketHealth.ManualStatus.BOOK_STALE,feed.manualLimit(SAMSUNG));
        advance(8000);
        currentFrame(false,0);
        assertEquals(ready,feed.manualLimit(SAMSUNG));
        assertFalse(feed.eligible(SAMSUNG));
        sendBook(Venue.KRX,false,"090013");
        assertEquals(LiveMarketHealth.ManualStatus.BOOK_EMPTY,feed.manualLimit(SAMSUNG));
        currentFrame(false,0);
        receive(frame("005930",true,102).replace("090001","090013").replace("^20^N^","^20^Y^"));
        assertEquals(LiveMarketHealth.ManualStatus.TRADE_UNSAFE,feed.manualLimit(SAMSUNG));
        chart.close();
        assertEquals(LiveMarketHealth.ManualStatus.DISCONNECTED,feed.manualLimit(SAMSUNG));
    }

    @Test void latestTickIsVenueScopedAndLatePrintsNeverRefreshIt() {
        var chart = chart(5);
        com.stock.api.market.stream.LatestTickSource ticks = chart;
        for (var venue : Venue.values()) {
            sendTrade(venue, 101, "090002");
            var market = key(venue, Channel.TRADE).market();
            assertEquals(market, ticks.latestTick(market).orElseThrow().key().market());
        }
        var nxt = key(Venue.NXT, Channel.TRADE).market();
        var unified = key(Venue.INTEGRATED, Channel.TRADE).market();
        chart.select(Venue.NXT);
        assertTrue(ticks.freshTick(nxt,clock.instant(),3000).isPresent());
        assertTrue(ticks.latestTick(second.market()).isEmpty());
        assertTrue(ticks.latestTick(new MarketKey(nxt.symbol(), Venue.NXT, DAY.minusDays(1))).isEmpty());
        advance(2500);
        sendTrade(Venue.NXT, 102, "090001");
        sendTrade(Venue.KRX, 102, "090004");
        assertEquals(101,ticks.latestTick(nxt).orElseThrow().tick().cumulativeVolume());
        advance(500);
        assertTrue(ticks.freshTick(nxt,clock.instant(),3000).isEmpty());
        assertTrue(ticks.freshTick(SAMSUNG,clock.instant(),3000).isPresent());
        sendTrade(Venue.INTEGRATED, 105, "090005");
        assertTrue(ticks.latestTick(unified).isEmpty());
        chart.close();
        assertTrue(ticks.latestTick(nxt).isEmpty());
    }

    @Test void switchesOnlyAfterAValidBookWithoutRestartingAnyTrades() {
        var chart = chart(5);
        var generations = new EnumMap<Venue, Long>(Venue.class);
        for (var venue : Venue.values()) {
            sendTrade(venue, 101);
            var t = (MarketEvent.Trade) received.getLast();
            assertTrue(chart.accepts(t));
            generations.put(venue, t.generation());
        }
        var old = "H0STASP0";
        for (var next : List.of(Venue.NXT, Venue.INTEGRATED, Venue.KRX)) {
            var target = switch (next) {
                case KRX -> "H0STASP0";
                case NXT -> "H0NXASP0";
                case INTEGRATED -> "H0UNASP0";
            };
            assertEquals(BookState.WAITING, chart.select(next).state());
            assertTrue(chart.view().book().isEmpty());
            assertEquals(target, ack("005930", true));
            sendBook(next, false);
            ms.addAndGet(350);
            feed.tick();
            assertTrue(sent.isEmpty(), "must keep old book until new one is usable");
            assertTrue(chart.view().book().isEmpty());
            sendBook(next, true);
            assertEquals(next, chart.view().book().orElseThrow().key().market().venue());
            assertEquals(old, ack("005930", false));
            old = target;
        }
        for (var venue : Venue.values()) {
            sendTrade(venue, 102);
            var t = (MarketEvent.Trade) received.getLast();
            assertEquals(venue, t.key().market().venue());
            assertEquals(generations.get(venue), t.generation());
        }
        verify(client, times(3)).snapshot(any(), any(), any(), any());
        assertEquals(1, peers.size());
        chart.close();
        verify(sockets.getFirst()).abort();
    }

    @Test void accountBoundChartsPersistRecoveredBarsOffSocketAndRespectRevocation() {
        var active = new AtomicBoolean(true);
        var loggedIn = new AtomicBoolean(true);
        var store = mock(CandleStore.class);
        var repair = mock(CandleTimeline.HistoryRepair.class);
        when(store.source()).thenReturn(MarketDataProvider.Source.REPLAY);
        assertThrows(IllegalArgumentException.class, () -> feed.bindCharts(42, active::get, store, repair));
        when(store.source()).thenReturn(MarketDataProvider.Source.LIVE);
        assertThrows(IllegalStateException.class, () -> feed.bindCharts(99, active::get, store, repair));
        var charts = feed.bindCharts(42, active::get, store, repair);
        assertTrue(charts.scope(99, loggedIn::get).isEmpty());
        var scope = charts.scope(42, loggedIn::get).orElseThrow();
        var start = LocalTime.of(9, 0);
        var bar = new MinuteCandle(SAMSUNG, start, 98, 100, 98, 100, 2, MinuteCandle.State.CONFIRMED);
        var socketThread = Thread.currentThread();
        when(repair.load(SAMSUNG, start, start)).thenAnswer(call -> {
            assertNotSame(socketThread, Thread.currentThread());
            return Optional.of(new CandleTimeline.Repair(List.of(bar), 101));
        });
        when(store.before(SAMSUNG, Optional.empty(), 200)).thenReturn(List.of(bar));
        try (var chart = scope.openChart().apply(SAMSUNG)) {
            feed.tick();
            for (int i = 0; i < 4; i++) ack("005930", true);
            sendTrade(Venue.KRX, 101);
            clock.advanceTo(OPEN.plusSeconds(62));
            verify(store, timeout(4000)).replace(SAMSUNG, start, start, List.of(bar));
            assertEquals(List.of(bar), scope.history().before(SAMSUNG, Optional.empty(), 200));
            loggedIn.set(false);
            assertFalse(scope.authorized().getAsBoolean());
            assertThrows(IllegalStateException.class, () -> scope.history().before(SAMSUNG, Optional.empty(), 200));
            assertThrows(IllegalStateException.class, () -> scope.openChart().apply(SAMSUNG));
            assertTrue(charts.scope(42, () -> true).isPresent());
            active.set(false);
            assertTrue(charts.scope(42, () -> true).isEmpty());
        }
        active.set(true);
        feed.close();
        assertTrue(charts.scope(42, () -> true).isEmpty());
    }

    @Test void slowHistoryDoesNotBlockPreviewAndFinalBarReplacesPartialVolume() throws Exception {
        feed.close();
        clock.advanceTo(OPEN.plusSeconds(1805));
        var messages = new LinkedBlockingQueue<MarketCandle>();
        var stored = new ConcurrentSkipListMap<LocalTime, MinuteCandle>();
        feed = new KisMarketProvider(client, 42, "key", "secret", new Policy(5000, 10000, 90000, 12000),
                () -> access, event -> {
                    if (event instanceof MarketCandle candle) {
                        if (candle.candle().state() == MinuteCandle.State.CONFIRMED)
                            assertEquals(candle.candle(), stored.get(candle.candle().start()));
                        messages.add(candle);
                    }
                }, 4, clock, ms::get, false);
        var store = new CandleStore() {
            public MarketDataProvider.Source source() { return MarketDataProvider.Source.LIVE; }
            public List<MinuteCandle> before(MarketKey market, Optional<LocalTime> until, int limit) {
                return List.copyOf(stored.headMap(until.orElse(LocalTime.MAX)).values());
            }
            public void save(MinuteCandle row) { stored.put(row.start(),row); }
            public void replace(MarketKey market, LocalTime from, LocalTime through, List<MinuteCandle> rows) {
                rows.forEach(this::save);
            }
        };
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var json = new ObjectMapper();
        var repair = new KisMinuteRepair(clock, (key, cursor) -> {
            assertEquals(SAMSUNG,key);
            if (cursor.equals(LocalTime.of(9,29))) {
                entered.countDown();
                assertTrue(resume.await(8,TimeUnit.SECONDS));
                return json.readTree("""
                        {"rt_cd":"0","output2":[{"stck_bsop_date":"20261224","stck_cntg_hour":"092900",
                        "stck_oprc":"90","stck_hgpr":"95","stck_lwpr":"88","stck_prpr":"92","cntg_vol":"10"}]}
                        """);
            }
            if (cursor.isBefore(LocalTime.of(9,29))) return json.readTree("""
                    {"rt_cd":"0","output2":[]}
                    """);
            return json.readTree("""
                    {"rt_cd":"0","output1":{"acml_vol":"103"},"output2":[
                    {"stck_bsop_date":"20261224","stck_cntg_hour":"093100","cntg_vol":"1"},
                    {"stck_bsop_date":"20261224","stck_cntg_hour":"093000","stck_oprc":"97","stck_hgpr":"101",
                     "stck_lwpr":"96","stck_prpr":"100","cntg_vol":"7"}]}
                    """);
        });
        var charts = feed.bindCharts(42, () -> true, store, repair);
        var scope = charts.scope(42, () -> true).orElseThrow();
        try (var chart = scope.openChart().apply(SAMSUNG)) {
            feed.tick();
            for (int i = 0; i < 4; i++) ack("005930",true);
            var history = CompletableFuture.supplyAsync(() -> scope.history().before(SAMSUNG,Optional.empty(),200));
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            currentFrame(true,101);
            var first = messages.poll(4,TimeUnit.SECONDS);
            assertNotNull(first);
            assertEquals(TRADES,first.key());
            assertEquals(MinuteCandle.State.PROVISIONAL,first.candle().state());
            assertEquals(1,first.candle().volume());
            currentFrame(true,101);
            currentFrame(true,102);
            var second = messages.poll(4,TimeUnit.SECONDS);
            assertNotNull(second);
            assertEquals(2,second.candle().volume());
            assertFalse(history.isDone());
            resume.countDown();
            var rows = history.get(3,TimeUnit.SECONDS);
            assertEquals(List.of(10L,2L),rows.stream().map(MinuteCandle::volume).toList());
            assertEquals(second.candle(),rows.getLast());
            clock.advanceTo(OPEN.plusSeconds(1862));
            var complete = messages.poll(4,TimeUnit.SECONDS);
            assertNotNull(complete);
            assertEquals(first.generation(),complete.generation());
            assertEquals(new MinuteCandle(SAMSUNG,LocalTime.of(9,30),97,101,96,100,7,
                    MinuteCandle.State.CONFIRMED),complete.candle());
            assertTrue(feed.currentMinute(SAMSUNG).isEmpty());
            assertEquals(2,stored.size());
            assertTrue(messages.isEmpty());
        } finally {
            resume.countDown();
        }
    }

    @Test void twoSymbolsAcrossMinuteBoundaryRecoverSixCandlesWithoutMixingLateFrames() {
        var nxt = key(Venue.NXT, Channel.TRADE);
        var retired = new CompletableFuture<Long>();
        when(client.snapshot(eq(nxt.market()), any(), any(), any()))
                .thenReturn(retired).thenReturn(CompletableFuture.completedFuture(100L));
        var first = chart(9);
        assertFalse(retired.isDone());
        verify(client).snapshot(eq(nxt.market()), any(), any(), any());
        var other = feed.openChart(second.market());
        for (int i = 0; i < 4; i++) ack("000660", true);
        peers.getFirst().onClose(sockets.getFirst(), 1011, "fixture");
        advance(1000);
        for (var symbol : List.of("005930", "000660")) {
            for (int i = 0; i < 4; i++) ack(symbol, true);
        }
        int before = received.size();
        retired.complete(999L);
        peers.getFirst().onText(sockets.getFirst(), frame("005930", true, 101), true);
        assertEquals(before, received.size());
        var store = mock(CandleStore.class);
        when(store.source()).thenReturn(MarketDataProvider.Source.LIVE);
        var timelines = new LinkedHashMap<MarketKey, CandleTimeline>();
        var prices = new LinkedHashMap<MarketKey, Integer>();
        for (var symbol : List.of("005930", "000660")) {
            for (var venue : Venue.values()) prices.put(new MarketKey(symbol, venue, DAY), 100 + prices.size() * 10);
        }
        // Each of the six series has distinct prices and a REST-only trade in the closed minute.
        var repair = new KisMinuteRepair(clock, (market, cursor) -> {
            int p = prices.get(market);
            return new ObjectMapper().readTree("""
                {"rt_cd":"0","output1":{"acml_vol":"103"},"output2":[
                 {"stck_bsop_date":"20261224","stck_cntg_hour":"090100","cntg_vol":"2"},
                 {"stck_bsop_date":"20261224","stck_cntg_hour":"090000","cntg_vol":"2",
                  "stck_oprc":"%d","stck_hgpr":"%d","stck_lwpr":"%d","stck_prpr":"%d"}]}
                """.formatted(p - 1, p, p - 1, p));
        });
        for (var market : prices.keySet()) {
            var series = new CandleTimeline(market, MarketDataProvider.Source.LIVE, clock, Duration.ZERO, repair, store);
            series.gap(OPEN.plusSeconds(55));
            timelines.put(market, series);
        }
        int secondsFromOpen = 59;
        for (var selection : List.of(Venue.NXT, Venue.INTEGRATED, Venue.KRX)) {
            clock.advanceTo(OPEN.plusSeconds(secondsFromOpen));
            String time = java.time.format.DateTimeFormatter.ofPattern("HHmmss").withZone(KST).format(clock.instant());
            assertEquals(BookState.WAITING, first.select(selection).state());
            ack("005930", true);
            sendBook(selection, true, time);
            assertEquals(selection, first.view().book().orElseThrow().key().market().venue());
            ack("005930", false);
            for (var market : prices.keySet()) {
                var tr = switch (market.venue()) {
                    case KRX -> "H0STCNT0";
                    case INTEGRATED -> "H0UNCNT0";
                    case NXT -> "H0NXCNT0";
                };
                int offset = secondsFromOpen - 59;
                var message = frame(market.symbol(), true, 101 + offset).replace("H0STCNT0", tr)
                        .replace("090001", time).replace("^100^", "^" + (prices.get(market) + offset) + "^");
                int count = received.size();
                peers.getLast().onText(sockets.getLast(), message, true);
                peers.getLast().onText(sockets.getLast(), message, true);
                assertEquals(count + 1, received.size());
                var trade = assertInstanceOf(MarketEvent.Trade.class, received.getLast());
                assertEquals(market, trade.key().market());
                assertEquals(market.symbol().equals("005930"), first.accepts(trade));
                assertEquals(market.symbol().equals("000660"), other.accepts(trade));
                timelines.get(market).accept(trade);
            }
            secondsFromOpen++;
        }
        var start = LocalTime.of(9, 0);
        for (var market : prices.keySet()) {
            var series = timelines.get(market);
            assertTrue(series.advance());
            int p = prices.get(market);
            verify(store).replace(market, start, start, List.of(new MinuteCandle(market, start,
                    p - 1, p, p - 1, p, 2, MinuteCandle.State.CONFIRMED)));
            assertEquals(new MinuteCandle(market, start.plusMinutes(1), p + 1, p + 2, p + 1, p + 2, 2,
                    MinuteCandle.State.PROVISIONAL), series.preview(start.plusMinutes(1)).orElseThrow());
        }
        assertEquals(2, peers.size());
    }

    @Test void tabAndOrderReferencesSurviveChartSwitchAndTabClosure() {
        var one = chart(5);
        var other = feed.openChart(SAMSUNG);
        var order = feed.acquire(key(Venue.KRX, Channel.BOOK));
        var orderTrades = feed.acquire(TRADES);
        assertEquals(BookState.READY, other.view().state());
        one.select(Venue.NXT);
        assertEquals("H0NXASP0", ack("005930", true));
        sendBook(Venue.NXT, true);
        other.close();
        ms.addAndGet(350);
        feed.tick();
        assertTrue(sent.isEmpty());
        one.close();
        sendTrade(Venue.KRX, 101);
        sendBook(Venue.KRX, true);
        assertTrue(order.canEvaluate(((MarketEvent.Book) received.getLast()).generation()));
        verify(sockets.getFirst(), never()).abort();
        order.close();
        orderTrades.close();
        verify(sockets.getFirst()).abort();
    }

    @Test void tenSimultaneousChartsDoNotTimeOutWhileBooksAreQueued() {
        feed.close();
        feed = provider(41);
        var charts = new ArrayList<KisChartSubscription>();
        for (int i = 0; i < 10; i++) {
            charts.add(feed.openChart(new MarketKey("10000" + i, Venue.KRX, DAY)));
        }
        feed.tick();
        for (int i = 0; i < 40; i++) {
            var symbol = "10000" + (i / 4);
            var tr = ack(symbol, true);
            if (i % 4 == 3) {
                assertEquals("H0STASP0", tr);
                send(symbol, false, 0);
                assertEquals(BookState.READY, charts.get(i / 4).view().state());
            }
            if (i == 34) {
                // 12.25 s since selection, but registrations 36 and 40 are still queued.
                assertEquals(List.of(BookState.WAITING, BookState.WAITING),
                        charts.subList(8, 10).stream().map(chart -> chart.view().state()).toList());
            }
        }
        assertEquals(14000, ms.get());
        assertTrue(sent.isEmpty());
        charts.forEach(KisChartSubscription::close);
        verify(sockets.getFirst()).abort();
    }

    @Test void sharedBudgetLetsTenDistinctChartsFitAndReleasesFailedAcquisitions() {
        feed.close();
        feed = provider(41);
        var charts = new ArrayList<KisChartSubscription>();
        for (int i = 0; i < 10; i++) {
            var chart = feed.openChart(new MarketKey("10000" + i, Venue.KRX, DAY));
            assertEquals(BookState.WAITING, chart.view().state());
            charts.add(chart);
        }
        try (var shared = feed.openChart(new MarketKey("100000", Venue.KRX, DAY))) {
            assertEquals(BookState.WAITING, shared.view().state());
            assertThrows(KisMarketProvider.CapacityExceeded.class, () -> feed.openChart(SAMSUNG));
            charts.getFirst().close();
            // The duplicate viewer still needs all four channels.
            assertThrows(KisMarketProvider.CapacityExceeded.class, () -> feed.openChart(SAMSUNG));
        }
        try (var next = feed.openChart(second.market());
             var extraBook = feed.openChart(new MarketKey("100001", Venue.NXT, DAY))) {
            assertEquals(BookState.WAITING, next.view().state());
            assertFalse(next.displays(second.market()));
            // A leaked partial acquisition would have consumed the last free slot.
            assertEquals(BookState.WAITING, extraBook.view().state());
        }
    }

    @Test void insufficientCapacityDoesNotReleaseExistingSubscriptions() {
        var chart = chart(4);
        assertEquals(BookState.NO_CAPACITY, chart.select(Venue.NXT).state());
        assertTrue(chart.view().book().isEmpty());
        assertEquals(BookState.READY, chart.select(Venue.KRX).state());
        ms.addAndGet(350);
        feed.tick();
        assertTrue(sent.isEmpty());
        chart.close();
        var onlyTrades = chart(3);
        assertEquals(BookState.NO_CAPACITY, onlyTrades.view().state());
        assertFalse(onlyTrades.displays(SAMSUNG));
        for (var venue : Venue.values()) {
            sendTrade(venue, 101);
            assertTrue(onlyTrades.accepts((MarketEvent.Trade) received.getLast()));
        }
        onlyTrades.close();
        feed.close();
        feed = provider(2);
        assertThrows(KisMarketProvider.CapacityExceeded.class, () -> feed.openChart(SAMSUNG));
        feed.tick();
        assertEquals(2, peers.size(), "a failed open must not leak subscriptions");
    }

    @Test void supersededRequestsAndLateBooksCannotSelectTheWrongMarket() {
        var chart = chart(5);
        chart.select(Venue.NXT);
        assertEquals("H0NXASP0", ack("005930", true));
        chart.select(Venue.INTEGRATED);
        sendBook(Venue.NXT, true);
        assertEquals(BookState.WAITING, chart.view().state());
        assertEquals("H0NXASP0", ack("005930", false));
        assertEquals("H0UNASP0", ack("005930", true));
        sendBook(Venue.INTEGRATED, true);
        assertEquals("H0STASP0", ack("005930", false));
        assertEquals(Venue.INTEGRATED, chart.view().book().orElseThrow().key().market().venue());
        chart.select(Venue.NXT);
        assertEquals(BookState.READY, chart.select(Venue.INTEGRATED).state());
        ms.addAndGet(350);
        feed.tick();
        assertTrue(sent.isEmpty());
    }

    private void requestNxtBook(KisChartSubscription chart) {
        assertEquals(BookState.WAITING, chart.select(Venue.NXT).state());
        ms.addAndGet(350);
        feed.tick();
        assertTrue(sent.remove().contains("H0NXASP0"));
    }

    @Test void rejectedRetiredBookCannotRejectTheNextViewerOfTheSameRoute() {
        var first = chart(5);
        requestNxtBook(first);
        assertEquals(BookState.READY, first.select(Venue.KRX).state());
        var second = feed.openChart(key(Venue.NXT, Channel.BOOK).market());
        assertEquals(BookState.WAITING, second.view().state());
        receive("""
                {"header":{"tr_id":"H0NXASP0","tr_key":"005930"},"body":{"rt_cd":"1"}}
                """);
        assertEquals(BookState.WAITING, second.view().state());
        assertEquals("H0NXASP0", ack("005930", true));
        assertEquals(BookState.WAITING, second.view().state());
        sendBook(Venue.NXT, true);
        assertEquals(BookState.READY, second.view().state());
        assertEquals(BookState.READY, first.view().state());
        verify(sockets.getFirst(), never()).abort();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lateBookEventsCannotBeatTheNextExpiryTick(boolean lateAck) {
        var first = feed.openChart(SAMSUNG);
        feed.tick();
        for (String tr : List.of("H0STCNT0", "H0NXCNT0", "H0UNCNT0")) assertEquals(tr, ack("005930", true));
        advance(350);
        assertTrue(sent.remove().contains("H0STASP0"));
        String success = """
                {"header":{"tr_id":"H0STASP0","tr_key":"005930"},"body":{"rt_cd":"0","msg_cd":"OPSP0000"}}
                """;
        if (!lateAck) receive(success);
        advance(1_000);
        var second = feed.openChart(SAMSUNG);
        advance(10_999);
        assertEquals(BookState.WAITING, first.view().state());
        assertEquals(BookState.WAITING, second.view().state());

        // The socket callback wins the race against the next scheduled tick.
        ms.addAndGet(2);
        clock.advanceTo(clock.instant().plusMillis(2));
        if (lateAck) receive(success);
        currentFrame(false, 0);
        assertEquals(BookState.TIMED_OUT, first.view().state());
        assertFalse(first.displays(SAMSUNG));
        assertEquals(lateAck ? BookState.TIMED_OUT : BookState.READY, second.view().state());
        assertEquals(!lateAck, second.displays(SAMSUNG));
        if (lateAck) {
            assertEquals(LiveMarketHealth.ManualStatus.DISCONNECTED, feed.manualLimit(SAMSUNG));
            assertEquals("H0STASP0", ack("005930", false));
        } else {
            assertEquals(LiveMarketHealth.ManualStatus.READY, feed.manualLimit(SAMSUNG));
        }
        verify(sockets.getFirst(), never()).abort();
    }

    @Test void missingSharedBookAckExpiresAllWaitersWithoutRestartingOtherChannels() {
        var first = chart(5);
        requestNxtBook(first);
        ms.addAndGet(1000);
        var second = feed.openChart(key(Venue.NXT, Channel.BOOK).market());
        ms.addAndGet(10_999);
        feed.tick();
        assertEquals(BookState.WAITING, first.view().state());
        assertEquals(BookState.WAITING, second.view().state());
        ms.incrementAndGet();
        feed.tick();
        assertEquals(BookState.TIMED_OUT, first.view().state());
        assertEquals(BookState.TIMED_OUT, second.view().state());
        verify(sockets.getFirst(), never()).abort();
        assertEquals("H0NXASP0", ack("005930", false));
        sendBook(Venue.KRX, true);
        assertEquals(BookState.READY, first.select(Venue.KRX).state());
        assertEquals(BookState.WAITING, second.select(Venue.NXT).state());
        assertEquals("H0NXASP0", ack("005930", true));
        sendBook(Venue.NXT, true);
        assertEquals(BookState.READY, second.view().state());
        assertEquals(1, sockets.size());
    }

    @Test void confirmedSharedBookKeepsTheLaterViewersFirstBookDeadline() {
        var first = chart(5);
        requestNxtBook(first);
        ms.addAndGet(1000);
        var second = feed.openChart(key(Venue.NXT, Channel.BOOK).market());
        receive("""
                {"header":{"tr_id":"H0NXASP0","tr_key":"005930"},"body":{"rt_cd":"0","msg_cd":"OPSP0000"}}
                """);
        ms.addAndGet(11_000);
        feed.tick();
        assertEquals(BookState.TIMED_OUT, first.view().state());
        assertEquals(BookState.WAITING, second.view().state());
        sendBook(Venue.NXT, true);
        assertEquals(BookState.READY, second.view().state());
        verify(sockets.getFirst(), never()).abort();
    }

    @Test void missingBookAckExpiresTwelveSecondsAfterSendAndReleasesOnlyThatChannel() {
        var chart = chart(5);
        chart.select(Venue.NXT);
        ms.addAndGet(350);
        feed.tick();
        assertTrue(sent.remove().contains("H0NXASP0"));
        ms.addAndGet(11_999);
        feed.tick();
        assertEquals(BookState.WAITING, chart.view().state());
        ms.incrementAndGet();
        feed.tick();
        assertEquals(BookState.TIMED_OUT, chart.view().state());
        assertEquals("H0NXASP0", ack("005930", false));
        sendBook(Venue.KRX, true);
        assertEquals(BookState.READY, chart.select(Venue.KRX).state());
        verify(sockets.getFirst(), never()).abort();
    }

    @Test void reconnectRestartsFirstBookWaitOnlyWhenResent() {
        var chart = chart(5);
        chart.select(Venue.NXT);
        assertEquals("H0NXASP0", ack("005930", true));
        ms.addAndGet(11_000);
        peers.getFirst().onError(sockets.getFirst(), new IllegalStateException());
        ms.addAndGet(1000);
        feed.tick();
        assertEquals(BookState.WAITING, chart.view().state());
        for (var tr : List.of("H0STCNT0", "H0NXCNT0", "H0UNCNT0", "H0STASP0", "H0NXASP0"))
            assertEquals(tr, ack("005930", true));
        sendBook(Venue.NXT, true);
        assertEquals(BookState.READY, chart.view().state());
    }

    @Test void lateViewerOfStaleSharedBookGetsItsOwnFirstBookWait() {
        var first = chart(4);
        ms.addAndGet(13_000);
        var second = feed.openChart(SAMSUNG);
        ms.addAndGet(11_999);
        feed.tick();
        assertEquals(BookState.WAITING, second.view().state());
        ms.incrementAndGet();
        feed.tick();
        assertEquals(BookState.TIMED_OUT, second.view().state());
        sendBook(Venue.KRX, true);
        assertEquals(BookState.READY, first.view().state());
        assertTrue(sent.isEmpty());
    }

    @Test void deniedOrSilentNewBookDoesNotInterruptTheOldStream() {
        var chart = chart(5);
        chart.select(Venue.NXT);
        ms.addAndGet(350);
        feed.tick();
        assertTrue(sent.remove().contains("H0NXASP0"));
        peers.getFirst().onText(sockets.getFirst(), """
                {"header":{"tr_id":"H0NXASP0","tr_key":"005930"},"body":{"rt_cd":"1"}}
                """, true);
        assertEquals(BookState.REJECTED, chart.view().state());
        assertFalse(chart.displays(new MarketKey("005930", Venue.NXT, DAY)));
        assertEquals(BookState.READY, chart.select(Venue.KRX).state());
        chart.select(Venue.INTEGRATED);
        assertEquals("H0UNASP0", ack("005930", true));
        ms.addAndGet(11_999);
        feed.tick();
        assertEquals(BookState.WAITING, chart.view().state());
        ms.incrementAndGet();
        feed.tick();
        assertEquals(BookState.TIMED_OUT, chart.view().state());
        assertFalse(chart.displays(new MarketKey("005930", Venue.INTEGRATED, DAY)));
        sendBook(Venue.KRX, true);
        assertEquals(BookState.READY, chart.select(Venue.KRX).state());
        assertEquals("H0UNASP0", ack("005930", false));
        verify(sockets.getFirst(), never()).abort();
    }

    @Test void reconnectRestoresOnlyDesiredChannelsAndDoesNotExposeOldCachedBook() {
        var chart = chart(5);
        chart.select(Venue.NXT);
        ack("005930", true);
        sendBook(Venue.NXT, true);
        ack("005930", false);
        var old = chart.view().book().orElseThrow();
        peers.getFirst().onError(sockets.getFirst(), new IllegalStateException());
        assertTrue(chart.view().book().isEmpty());
        ms.addAndGet(1000);
        feed.tick();
        for (String tr : List.of("H0STCNT0", "H0NXCNT0", "H0UNCNT0", "H0NXASP0"))
            assertEquals(tr, ack("005930", true));
        assertTrue(chart.view().book().isEmpty());
        sendBook(Venue.NXT, true);
        assertNotEquals(old.generation(), chart.view().book().orElseThrow().generation());
    }

    @Test void activeNxtTrafficDoesNotRefreshKrxPricesOrCauseFalseKrxOutages() {
        var chart = chart(5);
        var lease = feed.acquire(TRADES);
        sendTrade(Venue.KRX, 101);
        var original = (MarketEvent.Trade) received.getLast();
        assertTrue(lease.canEvaluate(original.generation()));
        for (int i = 0; i < 5; i++) {
            ms.addAndGet(25_000);
            sendTrade(Venue.NXT, 101 + i);
            feed.tick();
        }
        assertEquals(BookState.STALE, chart.view().state());
        assertFalse(chart.displays(SAMSUNG));
        assertTrue(lease.isCurrent(original.generation()));
        assertFalse(lease.canEvaluate(original.generation()));
        assertFalse(received.stream().anyMatch(MarketGap.class::isInstance));
        sendTrade(Venue.KRX, 102);
        assertEquals(original.generation(), ((MarketEvent.Trade) received.getLast()).generation());
        assertFalse(lease.canEvaluate(original.generation()));
        sendBook(Venue.KRX, true);
        assertTrue(lease.canEvaluate(original.generation()));
        verify(client, times(3)).snapshot(any(), any(), any(), any());
        assertEquals(1, peers.size());
    }

    private static final String IV = "0123456789abcdef", KEY = "a".repeat(32);
    private static final KisCredentials CREDENTIALS =
            new KisCredentials("REAL", "key", "secret", "12345678", "01", "testHts");

    private KisExecutionSession session(long accountId) {
        var session = mock(KisExecutionSession.class);
        when(session.scope()).thenReturn(new Scope(new BrokerAccount(accountId), DAY));
        return session;
    }

    private void receive(String frame) {
        peers.getLast().onText(sockets.getLast(), frame, true);
    }

    private static void awaitRest(KisExecutionFeed feed, ExecutionFeedStatus.Rest rest) {
        org.awaitility.Awaitility.await().pollInSameThread().pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertEquals(rest, feed.snapshot(true).reconciliation()));
    }

    @Test void subscribedFeedRetriesFailedAndPartialReportsThenReturnsToNormalCadence() throws Exception {
        var session = session(42);
        var missing = new com.stock.api.order.execution.KisExecutions.Id(session.scope(), "00012", "0000000007");
        var complete = new com.stock.api.order.execution.ExecutionRecovery.Report(java.util.Map.of(), java.util.Set.of());
        when(session.refresh()).thenThrow(new IllegalStateException())
                .thenReturn(new com.stock.api.order.execution.ExecutionRecovery.Report(
                        java.util.Map.of(), java.util.Set.of(missing))).thenReturn(complete);
        try (var stream = new KisExecutionFeed("testHts", session, () -> true, clock)) {
            stream.subscription("approval", 0);
            stream.ack(new tools.jackson.databind.ObjectMapper().readTree(noticeAck("testHts", KEY)));
            stream.poll(0);
            awaitRest(stream, ExecutionFeedStatus.Rest.FAILED);
            stream.poll(10);
            stream.poll(4_009);
            verify(session).refresh();
            stream.poll(4_010);
            awaitRest(stream, ExecutionFeedStatus.Rest.INCOMPLETE);
            stream.poll(4_020);
            stream.poll(8_019);
            verify(session, times(2)).refresh();
            stream.poll(8_020);
            awaitRest(stream, ExecutionFeedStatus.Rest.COMPLETE);
            assertTrue(stream.snapshot(true).connected());
            assertNull(stream.snapshot(true).lastNoticeAt());
            stream.poll(8_030);
            stream.poll(38_019);
            verify(session, times(3)).refresh();
            stream.poll(38_020);
            verify(session, timeout(2000).times(4)).refresh();
        }
    }

    @Test void corruptNoticesCoalesceIntoOneReadWithoutInventingAFill() throws Exception {
        var session = session(42);
        var complete = new com.stock.api.order.execution.ExecutionRecovery.Report(java.util.Map.of(), java.util.Set.of());
        when(session.refresh()).thenReturn(complete);
        try (var stream = new KisExecutionFeed("testHts", session, () -> true, clock)) {
            stream.subscription("approval", 0);
            stream.ack(new tools.jackson.databind.ObjectMapper().readTree(noticeAck("testHts", KEY)));
            stream.poll(0);
            awaitRest(stream, ExecutionFeedStatus.Rest.COMPLETE);
            stream.receive("001", encrypted(KEY, "001", "truncated").split("[|]", 4)[3]);
            stream.receive("001", "!");
            org.awaitility.Awaitility.await().pollInSameThread().pollInterval(Duration.ofMillis(10))
                    .atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                        stream.poll(100);
                        stream.poll(4_100);
                        verify(session, times(2)).refresh();
                    });
            assertTrue(stream.subscribed());
            assertNull(stream.snapshot(true).lastNoticeAt());
            verify(session, never()).onNotice(any());
        }
    }

    @Test void contendedNoticeRetriesOnlyRestAndKeepsPrivateSubscription() throws Exception {
        var session = session(42);
        when(session.refresh()).thenReturn(new com.stock.api.order.execution.ExecutionRecovery.Report(
                java.util.Map.of(), java.util.Set.of()));
        when(session.onNotice(any())).thenThrow(new RecoveryLease.Busy());
        try (var privateFeed = new KisExecutionFeed("testHts", session, () -> true, clock)) {
            privateFeed.subscription("approval",0);
            privateFeed.ack(new tools.jackson.databind.ObjectMapper().readTree(noticeAck("testHts", KEY)));
            privateFeed.poll(0);
            var row = "test" + "^0".repeat(25);
            privateFeed.receive("001", encrypted(KEY,"001",row).split("[|]",4)[3]);
            // The single worker has finished the initial refresh when the notice is recorded.
            for (int i=0; i<100 && privateFeed.snapshot(true).lastNoticeAt()==null; i++) Thread.sleep(20);
            assertEquals(clock.instant(), privateFeed.snapshot(true).lastNoticeAt());
            assertTrue(privateFeed.subscribed());
            assertEquals(ExecutionFeedStatus.Rest.NOT_CHECKED, privateFeed.snapshot(true).reconciliation());
            privateFeed.poll(10);
            verify(session, times(1)).refresh();
            privateFeed.poll(1_110);
            verify(session, timeout(2000).times(2)).refresh();
            verify(session, times(1)).onNotice(row);
        }
    }

    @Test void incompleteDailyDoesNotErasePrivateAckAndNoticeCanRestoreCoverage() throws Exception {
        var session = session(42);
        var missing = new com.stock.api.order.execution.KisExecutions.Id(session.scope(),"00012","0000000007");
        when(session.refresh()).thenReturn(new com.stock.api.order.execution.ExecutionRecovery.Report(
                java.util.Map.of(), java.util.Set.of(missing)));
        when(session.onNotice(any())).thenReturn(new com.stock.api.order.execution.ExecutionRecovery.Report(
                java.util.Map.of(), java.util.Set.of()));
        feed.bindExecutions(CREDENTIALS, session, () -> true);
        feed.tick();
        feed.tick();
        assertEquals(ExecutionFeedStatus.Phase.CONNECTING, feed.executionSnapshot().phase());
        receive(noticeAck("testHts", KEY));
        for (int i=0; i<100 && feed.executionSnapshot().reconciliation()==ExecutionFeedStatus.Rest.NOT_CHECKED; i++)
            Thread.sleep(20);
        assertTrue(feed.executionFeedConnected());
        assertEquals(ExecutionFeedStatus.Rest.INCOMPLETE, feed.executionSnapshot().reconciliation());
        assertNull(feed.executionSnapshot().lastNoticeAt());
        receive(encrypted(KEY,"001","test" + "^0".repeat(25)));
        for (int i=0; i<100 && feed.executionSnapshot().reconciliation()!=ExecutionFeedStatus.Rest.COMPLETE; i++)
            Thread.sleep(20);
        var snapshot = feed.executionSnapshot();
        assertEquals(ExecutionFeedStatus.Rest.COMPLETE, snapshot.reconciliation());
        assertEquals(clock.instant(), snapshot.lastNoticeAt());
        assertTrue(snapshot.connected());
        ms.addAndGet(100_000);
        assertFalse(feed.executionSnapshot().connected());
    }

    private String noticeAck(String hts, String key) {
        return """
                {"header":{"tr_id":"H0STCNI0","tr_key":"%s","encrypt":"Y"},
                "body":{"rt_cd":"0","msg_cd":"OPSP0000","output":{"key":"%s","iv":"%s"}}}
                """.formatted(hts, key, IV);
    }

    private String encrypted(String key, String count, String text) throws Exception {
        var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(IV.getBytes(StandardCharsets.UTF_8)));
        return "1|H0STCNI0|" + count + "|" +
                Base64.getEncoder().encodeToString(cipher.doFinal(text.getBytes(StandardCharsets.UTF_8)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"N", "Y"})
    void noticesShareOneSocketAndOneSlotAndOnlyDecryptedRowsReachSession(String flag) throws Exception {
        var session = session(42);
        feed.bindExecutions(CREDENTIALS, session, () -> true);
        feed.acquire(TRADES);
        feed.acquire(second);
        feed.acquire(key(Venue.KRX, Channel.BOOK));
        assertThrows(KisMarketProvider.CapacityExceeded.class, () -> feed.acquire(key(Venue.NXT, Channel.TRADE)));
        feed.tick();
        feed.tick();
        var request = new ObjectMapper().readTree(sent.remove());
        assertEquals("test", request.at("/header/approval_key").asString());
        assertEquals("H0STCNI0", request.at("/body/input/tr_id").asString());
        assertEquals("testHts", request.at("/body/input/tr_key").asString());
        var one = "첫째" + "^0".repeat(25);
        var two = "둘째" + "^1".repeat(25);
        var batch = encrypted(KEY, "002", one + "^" + two + "^");
        receive(batch);
        receive(noticeAck("wrong", KEY));
        assertFalse(feed.executionFeedConnected());
        receive(batch);
        receive(noticeAck("testHts", KEY).replace("\"Y\"", "\"" + flag + "\""));
        assertTrue(feed.executionFeedConnected());
        receive("1|H0STCNI0|001|invalid!");
        receive("0|H0STCNI0|001|" + one);
        receive(batch.replace("CNI0", "CNI9"));
        receive(batch.replace("|002|", "|001|"));
        peers.getLast().onText(sockets.getLast(), batch.substring(0, 20), false);
        receive(batch.substring(20));
        verify(session, timeout(2000)).onNotice(two);
        verify(session, times(2)).onNotice(any());
        verify(session).onNotice(one);
        assertTrue(received.isEmpty());
        ack("005930", true);
        assertEquals(1, peers.size());
        feed.close();
        verify(session, timeout(2000)).close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown", "missing", "failed", "rejected", "identity", "key", "iv"})
    void privateAckStillRequiresIdentitySuccessAndValidKeyMaterial(String fault) throws Exception {
        var session = session(42);
        feed.bindExecutions(CREDENTIALS, session, () -> true);
        feed.acquire(TRADES);
        feed.tick();
        feed.tick();
        assertTrue(sent.remove().contains("H0STCNI0"));
        var ack = noticeAck("testHts", KEY).replace("\"Y\"", "\"N\"");
        receive(switch (fault) {
            case "unknown" -> ack.replace("\"N\"", "\"X\"");
            case "missing" -> ack.replace(",\"encrypt\":\"N\"", "");
            case "failed" -> ack.replace("\"0\"", "\"1\"");
            case "rejected" -> ack.replace("OPSP0000", "OPSP0017");
            case "identity" -> ack.replace("testHts", "wrong");
            case "key" -> ack.replace(KEY, "short");
            case "iv" -> ack.replace(IV, "short");
            default -> throw new AssertionError(fault);
        });
        receive(encrypted(KEY, "001", "ignored" + "^0".repeat(25)));
        verify(session, after(120).never()).onNotice(any());
    }

    @Test void rejectedPrivateAckDoesNotBlockQuotesOrRecoveryAndLateKeysCannotCrossConnections() throws Exception {
        var session = session(42);
        var release = new CompletableFuture<Void>();
        when(session.refresh()).thenAnswer(call -> {
            release.get(5, TimeUnit.SECONDS);
            return new com.stock.api.order.execution.ExecutionRecovery.Report(Map.of(), Set.of());
        });
        var active = new AtomicBoolean(true);
        feed.bindExecutions(CREDENTIALS, session, active::get);
        feed.acquire(TRADES);
        feed.tick();
        feed.tick();
        sent.remove();
        receive(noticeAck("testHts", "short"));
        assertFalse(feed.executionFeedConnected());
        var row = "old" + "^0".repeat(25);
        var old = encrypted(KEY, "001", row);
        receive(old);
        ack("005930", true);
        verify(session, timeout(2000)).refresh();
        ms.addAndGet(30_000);
        // A retry can fall between refresh() entry and the worker clearing its busy flag.
        try {
            feed.tick();
            assertTrue(sent.remove().contains("H0STCNI0"));
            verify(session, times(1)).refresh();
        } finally {
            release.complete(null);
        }
        // Continue scheduler ticks without advancing another recovery interval.
        org.awaitility.Awaitility.await().pollInSameThread().pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                    feed.tick();
                    verify(session, times(2)).refresh();
                });
        receive(noticeAck("testHts", KEY));
        var oldPeer = peers.getLast();
        var oldSocket = sockets.getLast();
        oldPeer.onError(oldSocket, new RuntimeException());
        ms.addAndGet(1_000);
        feed.tick();
        feed.tick();
        assertTrue(sent.remove().contains("H0STCNI0"));
        assertFalse(feed.executionFeedConnected());
        oldPeer.onText(oldSocket, noticeAck("testHts", KEY), true);
        oldPeer.onText(oldSocket, old, true);
        receive(old);
        var current = "b".repeat(32);
        receive(noticeAck("testHts", current));
        assertTrue(feed.executionFeedConnected());
        receive(old);
        var next = "new" + "^1".repeat(25);
        receive(encrypted(current, "001", next));
        verify(session, timeout(2000)).onNotice(next);
        verify(session, never()).onNotice(row);
        active.set(false);
        receive(encrypted(current, "001", row));
        feed.tick();
        verify(sockets.getLast()).abort();
        feed.close();
        verify(session, timeout(2000)).close();
        verify(session, times(1)).onNotice(any());
    }

    @Test void blockedRecoveryAndFullQueueNeverRunDatabaseWorkOnSocketOrReplayObsoleteKeys() throws Exception {
        var session = session(42);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(session.refresh()).thenAnswer(i -> {
            entered.countDown();
            resume.await(5, TimeUnit.SECONDS);
            return null;
        });
        feed.bindExecutions(CREDENTIALS, session, () -> true);
        feed.tick();
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            feed.tick();
            sent.remove();
            receive(noticeAck("testHts", KEY));
            var old = encrypted(KEY, "001", "old" + "^0".repeat(25));
            for (int i = 0; i < 100; i++) receive(old);
            peers.getLast().onError(sockets.getLast(), new RuntimeException());
        } finally {
            resume.countDown();
        }
        ms.addAndGet(1_000);
        feed.tick();
        feed.tick();
        receive(noticeAck("testHts", KEY));
        var next = "fresh" + "^1".repeat(25);
        receive(encrypted(KEY, "001", next));
        verify(session, timeout(2000)).onNotice(next);
        verify(session, times(1)).onNotice(any());
    }

    @Test void bindingRejectsAnotherAccountOrCredentialBeforeOpeningSocket() {
        assertThrows(IllegalStateException.class, () -> feed.bindExecutions(CREDENTIALS, session(43), () -> true));
        var other = new KisCredentials("REAL", "other", "secret", "12345678", "01", "testHts");
        assertThrows(IllegalStateException.class, () -> feed.bindExecutions(other, session(42), () -> true));
        feed.tick();
        verify(client, never()).connect(any());
    }

    @Test void attachmentChecksStoredHtsAndRequiresAnActiveOwner() {
        var resolver = mock(KisAccountResolver.class);
        var vault = mock(KisVault.class);
        var owner = new KisVault.Owner(7, UUID.randomUUID());
        var sealed = new KisVault.Sealed(1, new byte[12], new byte[16], new byte[32]);
        when(resolver.requireOwnedAccount(7, 42)).thenReturn(new KisAccountResolver.Authorized(owner, sealed));
        when(vault.open(owner, sealed)).thenReturn(CREDENTIALS);
        var reads = mock(KisAuthenticatedClient.class);
        var attachment = new KisExecutionAttachment(resolver, vault, reads, new ObjectMapper(),
                received::add, mock(DataSource.class));
        assertThrows(SecurityException.class, () -> attachment.attach(7, 42, feed, "changed", () -> true));
        attachment.attach(7, 42, feed, "testHts", () -> false);
        feed.tick();
        verifyNoInteractions(reads);
        verify(client, never()).connect(any());
    }

    @Test void tradingDayChangeStopsPrivateProcessingAndRestRefresh() throws Exception {
        var session = session(42);
        feed.bindExecutions(CREDENTIALS, session, () -> true);
        feed.tick();
        feed.tick();
        verify(session, timeout(2000)).refresh();
        receive(noticeAck("testHts", KEY));
        clock.advanceTo(OPEN.plus(Duration.ofDays(1)));
        receive(encrypted(KEY, "001", "late" + "^1".repeat(25)));
        ms.addAndGet(31_000);
        feed.tick();
        verify(sockets.getLast()).abort();
        feed.close();
        verify(session, timeout(2000)).close();
        verify(session, never()).onNotice(any());
        verify(session).refresh();
    }

    @Test void rejectedPrivateSubscriptionLogsOnlyDiagnosticCode() {
        var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(KisExecutionFeed.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        log.addAppender(events);
        try {
            feed.bindExecutions(CREDENTIALS,session(42),()->true);
            feed.tick();
            feed.tick();
            assertTrue(sent.remove().contains("H0STCNI0"));
            receive("""
                    {"header":{},"body":{"rt_cd":"1","msg_cd":"OPSP0017","msg1":"sensitive-account-id"}}
                    """);
            assertFalse(feed.executionFeedConnected());
            var messages=events.list.stream().map(e->e.getFormattedMessage()).toList();
            assertTrue(messages.contains("KIS private WS stage=ACK_REJECTED code=OPSP0017"));
            assertTrue(messages.stream().noneMatch(line->line.contains("sensitive-account-id") || line.contains("testHts")));
        } finally {
            log.detachAppender(events);
            events.stop();
        }
    }
}
