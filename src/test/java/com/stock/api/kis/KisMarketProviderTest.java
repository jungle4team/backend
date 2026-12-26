package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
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

    private void ack(String symbol, boolean subscribe) {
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
            row[3] = "101"; row[13] = "99";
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
        assertThrows(IllegalStateException.class, () -> feed.acquire(new SubscriptionKey(42L,
                new MarketKey("123456", MarketKey.Venue.KRX, DAY), Channel.TRADE)));
        feed.tick();
        pair("005930", true);
        pair("000660", true);
        assertEquals(1, peers.size());
        a.close();
        a.close();
        send("005930", true, 101);
        var first = (MarketEvent.Trade) received.getFirst();
        assertFalse(a.isCurrent(first.generation()));
        assertTrue(b.isCurrent(first.generation()));
        assertFalse(b.canEvaluate(first.generation()));
        send("005930", false, 0);
        assertTrue(book.canEvaluate(first.generation()));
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
        pair("005930", true);
        send("005930", true, 101);
        assertFalse(next.isCurrent(first.generation()));
        next.close();
        c.close();
        verify(sockets.getFirst()).abort();
    }

    @Test void disconnectInvalidatesOldFramesAndRestoresBothSymbols() {
        var lease = feed.acquire(TRADES);
        feed.acquire(second);
        feed.tick();
        pair("005930", true);
        pair("000660", true);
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
        pair("000660", true);
        peers.getFirst().onText(sockets.getFirst(), frame("005930", true, 102), true);
        assertEquals(3, received.size());
        send("005930", true, 102);
        send("005930", false, 0);
        var current = (MarketEvent.Trade) received.getLast();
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
        pair("005930", true);
        ms.addAndGet(90_000);
        feed.tick();
        verify(sockets.getLast()).abort();
    }
}
