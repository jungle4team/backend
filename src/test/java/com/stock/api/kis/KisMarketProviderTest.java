package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.*;
import com.stock.api.market.stream.*;
import com.stock.api.market.subscription.MarketGap;
import java.net.http.WebSocket;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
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
    private final KisMarketProvider feed = new KisMarketProvider(client, 42, "key", "secret",
            new Policy(5000, 10000, 90000, 12000), () -> CompletableFuture.completedFuture("token"),
            received::add, 4, Clock.fixed(OPEN.plusSeconds(30), KST), ms::get, false);

    @BeforeEach void setup() {
        when(client.approval(any(), any())).thenReturn(CompletableFuture.completedFuture("test"));
        when(client.snapshot(any(), any(), any(), any())).thenAnswer(i -> CompletableFuture.completedFuture(100L));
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

    @Test void rejectedSubscriptionAndSilenceRetireTheSocket() {
        feed.acquire(TRADES);
        feed.tick();
        feed.tick();
        sent.remove();
        peers.getFirst().onText(sockets.getFirst(), """
                {"header":{"tr_id":"H0STCNT0"},"body":{"rt_cd":"1"}}
                """, true);
        verify(sockets.getFirst()).abort();
        ms.addAndGet(1000);
        feed.tick();
        ack("005930", true);
        ms.addAndGet(90_000);
        feed.tick();
        verify(sockets.getLast()).abort();
    }

    private SubscriptionKey key(Venue venue, Channel channel) {
        return new SubscriptionKey(42L, new MarketKey("005930", venue, DAY), channel);
    }

    private void sendTrade(Venue venue, long volume) {
        String tr = switch (venue) {
            case KRX -> "H0STCNT0";
            case NXT -> "H0NXCNT0";
            case INTEGRATED -> "H0UNCNT0";
        };
        peers.getLast().onText(sockets.getLast(), frame("005930", true, volume).replace("H0STCNT0", tr), true);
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
}
