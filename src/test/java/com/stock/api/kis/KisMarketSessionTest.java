package com.stock.api.kis;

import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.recovery.MarketRecovery.State;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.stream.MarketEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.stock.api.market.stream.MarketFixture.*;

class KisMarketSessionTest {
    private static final String SYMBOL = "005930";
    private static final URI SERVER = URI.create("ws://localhost");
    private final AtomicLong now = new AtomicLong();
    private final ReplayClock receiptClock = new ReplayClock(DAY.atTime(10, 15, 30).atZone(KST).toInstant());
    private final LinkedBlockingQueue<Peer> peers = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> requests = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<CompletableFuture<Long>> snapshots = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<Long> prices = new LinkedBlockingQueue<>();

    record Peer(WebSocket socket, WebSocket.Listener listener) {
        void send(String s) {
            listener.onText(socket, s.substring(0, 3), false);
            listener.onText(socket, s.substring(3), true);
        }

        void ack(String channel, String symbol) {
            send("""
                    {"header":{"tr_id":"%s","tr_key":"%s"},"body":{"rt_cd":"0","msg_cd":"OPSP0000"}}
                    """.formatted(channel, symbol));
        }
    }

    private KisMarketSession open() {
        return open(recovery -> new KisMarketSession.Events() {
            @Override public void trade(long id, TradeTick tick) {
                prices.add(tick.price());
            }
        });
    }

    private KisMarketSession open(Function<MarketRecovery, KisMarketSession.Events> events) {
        return open(SYMBOL, events);
    }

    private KisMarketSession open(String symbol, Function<MarketRecovery, KisMarketSession.Events> events) {
        HttpClient http = mock(HttpClient.class);
        WebSocket.Builder builder = mock(WebSocket.Builder.class);
        when(http.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any())).thenReturn(builder);
        when(builder.buildAsync(eq(SERVER), any())).thenAnswer(invocation -> {
            WebSocket socket = mock(WebSocket.class);
            when(socket.sendText(anyString(), eq(true))).thenAnswer(send -> {
                requests.add(send.getArgument(0));
                return CompletableFuture.completedFuture(socket);
            });
            when(socket.sendPong(any())).thenReturn(CompletableFuture.completedFuture(socket));
            WebSocket.Listener listener = invocation.getArgument(1);
            listener.onOpen(socket);
            peers.add(new Peer(socket, listener));
            return CompletableFuture.completedFuture(socket);
        });
        var recovery = new MarketRecovery(new MarketRecovery.Policy(5000, 10000, 90000, 12000),
                now::get, DAY, receiptClock);
        return new KisMarketSession(http, SERVER, symbol,
                () -> CompletableFuture.completedFuture("test"),
                recovery,
                () -> {
                    var response = new CompletableFuture<Long>();
                    snapshots.add(response);
                    return response;
                }, events.apply(recovery), ignored -> {});
    }

    @Test void alphanumericShortCodeIsSentUnchangedToBothChannels() throws Exception {
        try (var feed = open("0001A0", r -> new KisMarketSession.Events() {})) {
            for (int i = 0; i < 2; i++) {
                var request = requests.poll(4, TimeUnit.SECONDS);
                assertNotNull(request);
                assertEquals("0001A0", new ObjectMapper().readTree(request).at("/body/input/tr_key").asString());
            }
        }
        for (var invalid : new String[]{"0001A", "0001AA0", "0001a0", "0001#0"})
            assertThrows(IllegalArgumentException.class, () -> open(invalid, r -> new KisMarketSession.Events() {}));
    }

    private Peer subscribe() throws Exception {
        Peer peer = peers.poll(4, TimeUnit.SECONDS);
        assertNotNull(peer);
        for (String id : new String[]{"H0STCNT0", "H0STASP0"}) {
            String request = requests.poll(2, TimeUnit.SECONDS);
            assertNotNull(request);
            var input = new ObjectMapper().readTree(request).path("body").path("input");
            assertEquals(id, input.path("tr_id").asString());
            assertEquals(SYMBOL, input.path("tr_key").asString());
        }
        peer.ack("H0STCNT0", SYMBOL);
        peer.ack("H0STASP0", "000660");
        assertNull(snapshots.poll(150, TimeUnit.MILLISECONDS));
        peer.ack("H0STASP0", SYMBOL);
        return peer;
    }

    private static String row(int width, String price, String volume) {
        String[] fields = new String[width];
        Arrays.fill(fields, "0");
        fields[0] = SYMBOL;
        fields[1] = "101530";
        fields[2] = price;
        fields[3] = "100";
        fields[12] = "1";
        fields[13] = volume;
        if (width == 47) {
            fields[33] = "20261224";
            fields[34] = "20";
            fields[35] = "N";
        } else {
            fields[23] = fields[33] = "1";
        }
        fields[width - 1] = "2";
        return String.join("^", fields);
    }

    @Test void publishesScopedEventsOnlyAfterSnapshotAndKeepsEvaluationSeparate() throws Exception {
        var received = new ArrayList<Object>();
        var clock = Clock.fixed(DAY.atTime(10, 15, 30).atZone(KST).toInstant(), KST);
        try (var session = open(recovery -> new KisMarketEvents(42L, SAMSUNG, recovery, clock, received::add))) {
            var peer = subscribe();
            var snapshot = snapshots.poll(2, TimeUnit.SECONDS);
            assertNotNull(snapshot);
            peer.send("0|H0STCNT0|001|" + row(47, "99", "101"));
            snapshot.complete(100L);
            peer.send("0|H0STCNT0|001|" + row(47, "99", "101"));
            assertTrue(received.isEmpty());
            peer.send("0|H0STCNT0|001|" + row(47, "100", "102"));
            var first = assertInstanceOf(MarketEvent.Trade.class, received.getFirst());
            assertEquals(TRADES, first.key());
            assertFalse(first.status().canEvaluate());
            peer.send("0|H0STASP0|001|" + row(63, "0", "99"));
            assertInstanceOf(MarketEvent.Book.class, received.get(1));
            peer.send("0|H0STCNT0|001|" + row(47, "101", "103"));
            var next = assertInstanceOf(MarketEvent.Trade.class, received.get(2));
            assertEquals(clock.instant(), next.receivedAt());
            assertEquals(1L, next.generation());
            assertTrue(next.status().canEvaluate());
            peer.send("0|H0STCNT0|001|" + row(47, "101", "105"));
            assertEquals(3, received.size());
            assertEquals(State.RECOVERING, session.state());
        }
    }

    @Test void backloggedFramesDoNotKeepEvaluationOpenOrDisconnectTheSocket() throws Exception {
        try (var session = open()) {
            var peer = subscribe();
            var snapshot = snapshots.poll(2, TimeUnit.SECONDS);
            assertNotNull(snapshot);
            snapshot.complete(100L);
            String book = "0|H0STASP0|001|" + row(63, "0", "99");
            for (int second = 0; second <= 12; second++) {
                now.set(second * 1000L);
                receiptClock.advanceTo(DAY.atTime(10, 15, 30 + second).atZone(KST).toInstant());
                peer.send(book);
                peer.send("0|H0STCNT0|001|" + row(47, "100", Integer.toString(101 + second)));
                assertEquals(second < 5, session.canEvaluate(1));
            }
            assertEquals(MarketRecovery.Connection.CONNECTED, session.status().connection());
            var refresh = snapshots.poll(2, TimeUnit.SECONDS);
            assertNotNull(refresh);
            refresh.complete(113L);
            peer.send(book.replace("101530", "101542"));
            assertFalse(session.canEvaluate(1));
            peer.send("0|H0STCNT0|001|" + row(47, "100", "114").replace("101530", "101542"));
            assertTrue(session.canEvaluate(1));
        }
    }

    @Test void serverCloseReopensBothChannelsAndRejectsOldCallbacks() throws Exception {
        try (var session = open()) {
            Peer first = subscribe();
            var old = snapshots.poll(2, TimeUnit.SECONDS);
            assertNotNull(old);
            first.listener.onClose(first.socket, 1001, "going away");
            assertEquals(State.BACKOFF, session.state());
            now.set(1000);
            Peer second = subscribe();
            verify(first.socket).abort();
            old.complete(98L);
            first.listener.onError(first.socket, new RuntimeException());
            String trade = "0|H0STCNT0|002|" + row(47, "95", "99") + "^" + row(47, "96", "100");
            String book = "0|H0STASP0|001|" + row(63, "0", "94");
            var latest = snapshots.poll(2, TimeUnit.SECONDS);
            assertNotNull(latest);
            second.send(trade);
            second.send(book);
            assertTrue(prices.isEmpty());
            assertEquals(State.RECOVERING, session.state());
            latest.complete(98L);
            first.send(trade);
            assertTrue(prices.isEmpty());
            second.send(trade);
            assertTrue(prices.isEmpty());
            second.send("0|H0STCNT0|001|" + row(47, "97", "101"));
            assertEquals(97L, prices.remove());
            assertEquals(State.RECOVERING, session.state());
            second.send(book);
            assertEquals(State.LIVE, session.state());
            now.set(6000);
            String ping = "{\"header\":{\"tr_id\":\"PINGPONG\"}}";
            second.send(ping);
            verify(second.socket).sendPong(ByteBuffer.wrap(ping.getBytes(StandardCharsets.UTF_8)));
            assertEquals(State.STALE, session.state());
        }
    }

    @Test void rejectedSubscriptionAndMalformedTickFailClosed() throws Exception {
        try (var session = open()) {
            Peer first = peers.poll(3, TimeUnit.SECONDS);
            assertNotNull(first);
            assertNotNull(requests.poll(2, TimeUnit.SECONDS));
            assertNotNull(requests.poll(2, TimeUnit.SECONDS));
            first.send("""
                    {"header":{"tr_id":"H0STCNT0","tr_key":"005930"},"body":{"rt_cd":"1","msg_cd":"OPSP0008"}}
                    """);
            assertEquals(State.BACKOFF, session.state());
            now.set(1000);
            Peer second = subscribe();
            second.send("0|H0STCNT0|002|005930^123");
            assertEquals(State.BACKOFF, session.state());
            assertTrue(prices.isEmpty());
        }
    }
}
