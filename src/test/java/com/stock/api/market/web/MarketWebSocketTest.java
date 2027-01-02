package com.stock.api.market.web;

import com.stock.api.kis.KisChartSubscription;
import com.stock.api.kis.ReplayMarketProvider;
import com.stock.api.market.candle.CandleHistory;
import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.recovery.MarketRecovery.Policy;
import com.stock.api.market.stream.MarketCandle;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import com.stock.api.market.subscription.MarketGap;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.socket.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.market.candle.MinuteCandle.State.*;
import static com.stock.api.market.stream.MarketDataProvider.Source.REPLAY;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketWebSocketTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SUB = """
            {"type":"subscribe","symbol":"005930","venue":"KRX"}""";
    private static final String UNSUB = "{\"type\":\"unsubscribe\"}";
    private static final SubscriptionKey KEY = new SubscriptionKey(42L, SAMSUNG, Channel.TRADE, REPLAY);
    @TempDir Path temp;
    private final AtomicBoolean authorized = new AtomicBoolean(true);
    private final List<MarketEvent> published = new CopyOnWriteArrayList<>();
    private ReplayMarketProvider provider;
    private MarketWebSocket handler;
    private CandleHistory history = (market, before, limit) -> List.of();

    private String row(int second, boolean trade) {
        var fields = new String[trade ? 47 : 63];
        Arrays.fill(fields, "0");
        fields[0] = "005930";
        fields[1] = "0900%02d".formatted(second);
        if (trade) {
            fields[2] = "100"; fields[12] = "1"; fields[13] = Integer.toString(second + 10);
            fields[18] = "135.24"; fields[5] = "-3.45";
            fields[33] = "20261224"; fields[34] = "20"; fields[35] = "N"; fields[46] = "2";
        } else {
            fields[3] = "101"; fields[13] = "99"; fields[23] = "10"; fields[33] = "10";
            fields[43] = "82000"; fields[44] = "118000";
            fields[53] = "10"; fields[62] = "2";
        }
        return JSON.writeValueAsString(Map.of("at", OPEN.plusSeconds(second).toString(), "gen", 1,
                "venue", "KRX", "type", trade ? "trade" : "book", "fields", fields));
    }

    @BeforeEach void setup() throws Exception {
        var tape = Files.write(temp.resolve("synthetic.jsonl"), List.of(row(0, false), row(1, true),
                row(2, true), row(3, true), row(30, true)));
        provider = new ReplayMarketProvider(tape, 42, new Policy(5000, 10000, 90000, 12000), event -> {
            published.add((MarketEvent) event);
            handler.quote((MarketEvent) event);
        });
        handler = new MarketWebSocket(user -> user.getName().equals("allowed")
                ? Optional.of(new MarketAccess.Scope(42, REPLAY, DAY, provider.clock(), 10000,
                        provider::openChart, history, authorized::get)) : Optional.empty());
    }

    @AfterEach void shutdown() {
        handler.close();
        provider.close();
    }

    private class Tab {
        final WebSocketSession socket = mock(WebSocketSession.class);
        final BlockingQueue<PingMessage> pings = new LinkedBlockingQueue<>();
        final BlockingQueue<JsonNode> frames = new LinkedBlockingQueue<>();

        Tab(String name, String query) throws Exception {
            when(socket.getId()).thenReturn(UUID.randomUUID().toString());
            when(socket.getUri()).thenReturn(URI.create("ws://localhost/ws/market" + query));
            when(socket.isOpen()).thenReturn(true);
            if (name != null) when(socket.getPrincipal()).thenReturn(() -> name);
            doAnswer(call -> {
                if (call.getArgument(0) instanceof PingMessage ping) pings.add(ping);
                else frames.add(JSON.readTree(((TextMessage) call.getArgument(0)).getPayload()));
                return null;
            }).when(socket).sendMessage(any());
            handler.afterConnectionEstablished(socket);
        }

        Tab() throws Exception {
            this("allowed", "");
            next("connected");
        }

        void send(String payload) throws Exception { handler.handleMessage(socket, new TextMessage(payload)); }

        JsonNode next(String type) throws Exception {
            var frame = frames.poll(4, TimeUnit.SECONDS);
            assertNotNull(frame, type);
            assertEquals(type, frame.path("type").asString(), frame::toString);
            assertFalse(frame.toString().contains("accountId"));
            return frame;
        }

        void subscribe(String request) throws Exception {
            send(request);
            next("subscribed");
            next("status");
            next("history");
        }
    }

    @Test void stalePongDoesNotKeepADeadTabOrItsSubscriptionAlive() throws Exception {
        handler = new MarketWebSocket(user -> Optional.of(new MarketAccess.Scope(42, REPLAY, DAY,
                provider.clock(), 10000, provider::openChart, history, authorized::get)), 1);
        var tab = new Tab();
        tab.subscribe(SUB);
        var first = tab.pings.poll(4, TimeUnit.SECONDS);
        assertNotNull(first);
        handler.handleMessage(tab.socket, new PongMessage(first.getPayload().duplicate()));
        var second = tab.pings.poll(4, TimeUnit.SECONDS);
        assertNotNull(second);
        assertNotEquals(first.getPayload(), second.getPayload());
        handler.handleMessage(tab.socket, new PongMessage(first.getPayload().duplicate()));
        verify(tab.socket, timeout(5000)).close(CloseStatus.SESSION_NOT_RELIABLE);
        assertEquals(0, handler.activeRoutes());
        assertTrue(tab.frames.isEmpty());
        assertTrue(published.isEmpty());
    }

    @Test void disabledByDefault() {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.getEnvironment().setActiveProfiles("local");
            context.register(MarketWebSocketConfig.class);
            context.refresh();
            assertTrue(context.getBeansOfType(MarketWebSocket.class).isEmpty());
        }
    }

    @Test void enabledRouteUsesProviderEvents() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.getEnvironment().setActiveProfiles("local");
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "test", Map.of("market.websocket.enabled", "true")));
            context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("access",
                    (MarketAccess) user -> Optional.of(new MarketAccess.Scope(42, REPLAY, DAY,
                            provider.clock(), 10000, provider::openChart, history, authorized::get))));
            context.register(MarketWebSocketConfig.class);
            context.refresh();
            handler = context.getBean(MarketWebSocket.class);
            var mapping = context.getBean("webSocketHandlerMapping",
                    org.springframework.web.servlet.handler.AbstractUrlHandlerMapping.class);
            assertTrue(mapping.getHandlerMap().containsKey("/ws/market"));
            var tab = new Tab();
            tab.subscribe(SUB);
            advanceToTrade(tab);
            context.publishEvent(candleEvent(1, 1, PROVISIONAL));
            assertEquals("PROVISIONAL", tab.next("candle").at("/data/candle/state").asString());
            context.publishEvent(new MarketGap(KEY, 1, OPEN));
            tab.next("gap");
        }
    }

    private void advanceToTrade(Tab tab) throws Exception {
        provider.advance(Duration.ofSeconds(1));
        tab.next("status");
        tab.next("book");
        tab.next("trade");
        tab.next("status");
    }

    private MinuteCandle minute(MarketKey key, long volume, MinuteCandle.State state) {
        return new MinuteCandle(key, LocalTime.of(9, 0), 100, 103, 97, 101, volume, state);
    }

    private MarketCandle candleEvent(int second, long volume, MinuteCandle.State state) {
        return new MarketCandle(KEY, 1, OPEN.plusSeconds(second), minute(SAMSUNG, volume, state));
    }

    @Test void pushesFullSnapshotsSuppressesDuplicatesAndNeverRegressesAConfirmation() throws Exception {
        var tab = new Tab();
        tab.subscribe(SUB);
        advanceToTrade(tab);
        handler.candle(candleEvent(1, 4, PROVISIONAL));
        var first = tab.next("candle");
        assertEquals(1, first.path("revision").asLong());
        assertEquals("REPLAY", first.path("source").asString());
        assertEquals(DAY.toString(), first.path("tradingDay").asString());
        assertEquals(first.path("market"), first.at("/data/candle/market"));
        assertEquals(OPEN.plusSeconds(1).toString(), first.at("/data/receivedAt").asString());
        assertEquals("09:00:00", first.at("/data/candle/start").asString());
        assertEquals(4, first.at("/data/candle/volume").asLong());
        handler.candle(candleEvent(1, 4, PROVISIONAL));
        handler.candle(candleEvent(2, 7, PROVISIONAL));
        assertEquals(7, tab.next("candle").at("/data/candle/volume").asLong());
        handler.candle(candleEvent(1, 9, PROVISIONAL));
        handler.candle(candleEvent(3, 5, PROVISIONAL));
        handler.candle(candleEvent(62, 7, CONFIRMED));
        assertEquals("CONFIRMED", tab.next("candle").at("/data/candle/state").asString());
        handler.candle(candleEvent(63, 12, PROVISIONAL));
        handler.candle(candleEvent(62, 7, CONFIRMED));
        handler.candle(candleEvent(64, 11, CONFIRMED));
        assertEquals(11, tab.next("candle").at("/data/candle/volume").asLong());
        tab.send(UNSUB);
        tab.next("unsubscribed");
    }

    @Test void inFlightHistoryCannotRollBackLivePreviewOrConfirmation() throws Exception {
        var loading = new CountDownLatch(1);
        var unblock = new CompletableFuture<Void>();
        history = (market, before, limit) -> {
            loading.countDown();
            unblock.join();
            return List.of(minute(market, 3, before.isPresent() ? CONFIRMED : PROVISIONAL));
        };
        var tab = new Tab();
        try {
            tab.send(SUB);
            tab.next("subscribed");
            tab.next("status");
            assertTrue(loading.await(3, TimeUnit.SECONDS));
            advanceToTrade(tab);
            handler.candle(candleEvent(1, 4, PROVISIONAL));
            tab.next("candle");
        } finally {
            unblock.complete(null);
        }
        assertEquals(4, tab.next("history").at("/data/candles/0/volume").asLong());
        handler.candle(candleEvent(62, 10, CONFIRMED));
        tab.next("candle");
        tab.send("{\"type\":\"history\",\"before\":\"10:00\"}");
        assertEquals(10, tab.next("history").at("/data/candles/0/volume").asLong());
    }

    @Test void confirmedHistoryPreventsLateProvisionalAndResetsOnSelection() throws Exception {
        history = (market, before, limit) -> market.equals(SAMSUNG)
                ? List.of(minute(market, 10, CONFIRMED)) : List.of();
        var tab = new Tab();
        tab.subscribe(SUB);
        advanceToTrade(tab);
        handler.candle(candleEvent(1, 4, PROVISIONAL));
        tab.subscribe(SUB.replace("KRX", "NXT"));
        var nxt = new MarketKey("005930", MarketKey.Venue.NXT, DAY);
        handler.candle(new MarketCandle(new SubscriptionKey(42L, nxt, Channel.TRADE, REPLAY),
                1, OPEN, minute(nxt, 1, PROVISIONAL)));
        var update = tab.next("candle");
        assertEquals(2, update.path("revision").asLong());
        assertEquals("NXT", update.at("/market/venue").asString());
    }

    @Test void rejectsForeignSubscriptionsAndObsoleteGenerationsBeforeDelivery() throws Exception {
        var tab = new Tab();
        tab.subscribe(SUB);
        advanceToTrade(tab);
        for (var key : List.of(
                new SubscriptionKey(55L, SAMSUNG, Channel.TRADE, REPLAY),
                new SubscriptionKey(42L, SAMSUNG, Channel.TRADE),
                new SubscriptionKey(42L, new MarketKey("000660", MarketKey.Venue.KRX, DAY), Channel.TRADE, REPLAY),
                new SubscriptionKey(42L, new MarketKey("005930", MarketKey.Venue.NXT, DAY), Channel.TRADE, REPLAY),
                new SubscriptionKey(42L, new MarketKey("005930", MarketKey.Venue.KRX, DAY.minusDays(1)), Channel.TRADE, REPLAY))) {
            handler.candle(new MarketCandle(key, 1, OPEN, minute(key.market(), 99, CONFIRMED)));
        }
        handler.candle(new MarketCandle(KEY, 999, OPEN, minute(SAMSUNG, 99, CONFIRMED)));
        handler.candle(candleEvent(1, 2, PROVISIONAL));
        assertEquals(2, tab.next("candle").at("/data/candle/volume").asLong());
        authorized.set(false);
        handler.candle(candleEvent(62, 20, CONFIRMED));
        verify(tab.socket, timeout(3000)).close(CloseStatus.POLICY_VIOLATION);
        assertTrue(tab.frames.isEmpty());
    }

    @Test void candleRequiresMatchingTradeLease() {
        var row = minute(SAMSUNG, 1, PROVISIONAL);
        assertThrows(IllegalArgumentException.class, () -> new MarketCandle(KEY, 0, OPEN, row));
        assertThrows(IllegalArgumentException.class, () -> new MarketCandle(
                new SubscriptionKey(42L, SAMSUNG, Channel.BOOK, REPLAY), 1, OPEN, row));
        assertThrows(IllegalArgumentException.class, () -> new MarketCandle(KEY, 1, OPEN,
                minute(new MarketKey("005930", MarketKey.Venue.NXT, DAY), 1, PROVISIONAL)));
    }

    @Test void lateHistoryCannotOverwriteNewSelection() throws Exception {
        var started = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        history = (market, before, limit) -> {
            if (market.equals(SAMSUNG)) {
                started.countDown();
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ignored) { }
                finished.countDown();
                throw new IllegalStateException();
            }
            return List.of();
        };
        var tab = new Tab();
        tab.send(SUB);
        tab.next("subscribed");
        tab.next("status");
        assertTrue(started.await(3, TimeUnit.SECONDS));
        tab.subscribe(SUB.replace("KRX", "NXT"));
        assertTrue(finished.await(3, TimeUnit.SECONDS));
        tab.send(UNSUB);
        tab.next("unsubscribed");
    }

    @Test void requiresPrincipalAndServerGrantAndRejectsQuery() throws Exception {
        for (var tab : List.of(new Tab(null, ""), new Tab("other", ""), new Tab("allowed", "?accountId=42")))
            verify(tab.socket).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test void strictMessagesAndRevocation() throws Exception {
        var tab = new Tab();
        for (String request : List.of(SUB.replace("}", ",\"accountId\":42}"),
                SUB.replace("}", ",\"provider\":\"LIVE\"}"), SUB.replace("KRX", "XXX"),
                SUB.replace("005930", "123"), SUB + SUB, "{}", "{")) {
            tab.send(request);
            assertEquals("INVALID_REQUEST", tab.next("error").at("/data/code").asString());
        }
        tab.subscribe(SUB);
        authorized.set(false);
        tab.send(SUB);
        verify(tab.socket, timeout(3000)).close(CloseStatus.POLICY_VIOLATION);
        provider.advance(Duration.ofSeconds(2));
        assertTrue(published.isEmpty());
    }

    @Test void revocationDuringOpenClosesWithPolicyViolation() throws Exception {
        handler = new MarketWebSocket(user -> Optional.of(new MarketAccess.Scope(42, REPLAY, DAY,
                provider.clock(), 10000, market -> {
                    var chart = provider.openChart(market);
                    authorized.set(false);
                    return chart;
                }, history, authorized::get)));
        var tab = new Tab();
        tab.send(SUB);
        verify(tab.socket, timeout(3000)).close(CloseStatus.POLICY_VIOLATION);
        assertTrue(tab.frames.isEmpty());
        provider.advance(Duration.ofSeconds(1));
        assertTrue(published.isEmpty());
    }

    @Test void blockedWriteCannotDelayRevocationOrRetainLeases() throws Exception {
        var tab = new Tab();
        tab.subscribe(SUB);
        var writing = new CountDownLatch(1);
        var unblock = new CompletableFuture<Void>();
        doAnswer(call -> {
            writing.countDown();
            unblock.join(); // A transport write may ignore Thread.interrupt().
            return null;
        }).when(tab.socket).sendMessage(any());
        try {
            provider.advance(Duration.ofSeconds(1));
            assertTrue(writing.await(3, TimeUnit.SECONDS));
            authorized.set(false);
            verify(tab.socket, timeout(3000)).close(CloseStatus.POLICY_VIOLATION);
            provider.advance(Duration.ofSeconds(1));
            assertEquals(2, published.size());
        } finally {
            unblock.complete(null);
        }
    }

    @Test void chartReturnedAfterDisconnectIsReleased() throws Exception {
        var chart = mock(KisChartSubscription.class);
        var opening = new CountDownLatch(1);
        var unblock = new CompletableFuture<Void>();
        handler = new MarketWebSocket(user -> Optional.of(new MarketAccess.Scope(42, REPLAY, DAY,
                provider.clock(), 10000, market -> {
                    opening.countDown();
                    unblock.join();
                    return chart;
                }, history, authorized::get)));
        var tab = new Tab();
        try {
            tab.send(SUB);
            assertTrue(opening.await(3, TimeUnit.SECONDS));
            handler.afterConnectionClosed(tab.socket, CloseStatus.NORMAL);
            verify(tab.socket, timeout(3000)).close(CloseStatus.NORMAL);
        } finally {
            unblock.complete(null);
        }
        verify(chart, timeout(3000)).close();
        assertTrue(tab.frames.isEmpty());
    }

    @Test void queuedTradeFromEarlierVisitCannotCrossRoundTrip() throws Exception {
        var tab = new Tab();
        tab.subscribe(SUB);
        provider.advance(Duration.ofSeconds(1));
        tab.next("status");
        tab.next("book");
        tab.next("trade");
        tab.next("status");
        var writing = new CountDownLatch(1);
        var unblock = new CompletableFuture<Void>();
        doAnswer(call -> {
            TextMessage message = call.getArgument(0);
            writing.countDown();
            unblock.join();
            tab.frames.add(JSON.readTree(message.getPayload()));
            return null;
        }).when(tab.socket).sendMessage(any());
        try {
            tab.send("{}");
            assertTrue(writing.await(3, TimeUnit.SECONDS));
            tab.send(SUB.replace("KRX", "NXT"));
            tab.send(SUB);
            // Same key and still-current provider generation, but enqueued under revision 1.
            handler.candle(candleEvent(1, 99, CONFIRMED));
            provider.advance(Duration.ofSeconds(1));
        } finally {
            unblock.complete(null);
        }
        tab.next("error");
        tab.next("subscribed");
        tab.next("status");
        assertEquals(3, tab.next("subscribed").path("revision").asInt());
        tab.next("status");
        tab.next("book");
        tab.next("history");
        handler.candle(candleEvent(2, 5, PROVISIONAL));
        var candle = tab.next("candle");
        assertEquals(3, candle.path("revision").asLong());
        assertEquals(5, candle.at("/data/candle/volume").asLong());
        provider.advance(Duration.ofSeconds(1));
        var trade = tab.next("trade");
        assertEquals(3, trade.path("revision").asInt());
        assertEquals(OPEN.plusSeconds(3).toString(), trade.at("/data/receivedAt").asString());
    }

    @Test void shutdownRejectsLateConnections() throws Exception {
        handler.close();
        var tab = new Tab("allowed", "");
        verify(tab.socket, timeout(1000)).close(CloseStatus.GOING_AWAY);
        assertTrue(tab.frames.isEmpty());
    }

    @Test void rapidRoundTripDiscardsSupersededHistory() throws Exception {
        var loading = new CountDownLatch(1);
        var unblock = new CompletableFuture<Void>();
        var calls = new CopyOnWriteArrayList<String>();
        history = (market, before, limit) -> {
            calls.add(market.venue().name());
            loading.countDown();
            unblock.join();
            return List.of();
        };
        var tab = new Tab();
        try {
            tab.send(SUB);
            tab.next("subscribed");
            tab.next("status");
            assertTrue(loading.await(3, TimeUnit.SECONDS));
            tab.send(SUB.replace("KRX", "NXT"));
            tab.send(SUB.replace("KRX", "INTEGRATED"));
            tab.send(SUB);
            for (int revision = 2; revision <= 4; revision++) {
                assertEquals(revision, tab.next("subscribed").path("revision").asInt());
                tab.next("status");
            }
        } finally {
            unblock.complete(null);
        }
        assertEquals(4, tab.next("history").path("revision").asInt());
        assertEquals(List.of("KRX", "KRX"), calls);
        tab.send(UNSUB);
        tab.next("unsubscribed");
        provider.advance(Duration.ofSeconds(1));
        assertTrue(published.isEmpty());
    }

    @Test void simultaneousTabsReleaseAllLeases() throws Exception {
        var tabs = List.of(new Tab(), new Tab(), new Tab(), new Tab());
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CyclicBarrier(tabs.size());
            var tasks = tabs.stream().map(tab -> workers.submit(() -> {
                start.await(3, TimeUnit.SECONDS);
                for (int i = 0; i < 5; i++) {
                    tab.subscribe(SUB);
                    tab.subscribe(SUB.replace("KRX", "NXT"));
                    tab.send(UNSUB);
                    tab.next("unsubscribed");
                }
                return true;
            })).toList();
            for (var task : tasks) assertTrue(task.get(10, TimeUnit.SECONDS));
        }
        provider.advance(Duration.ofSeconds(1));
        assertTrue(published.isEmpty());
    }

    @Test void replaySendsNumbersFromTradeAndBookOnTheExistingSubscription() throws Exception {
        var tab = new Tab();
        tab.subscribe(SUB);
        provider.advance(Duration.ofSeconds(1));
        assertEquals("READY", tab.next("status").at("/data/book").asString());
        var ratio = tab.next("book").at("/data/book/quantityRatio");
        assertEquals(41, ratio.get("askPercent").doubleValue());
        assertEquals(59, ratio.get("bidPercent").doubleValue());
        var tick = tab.next("trade").at("/data/tick");
        assertEquals(-3.45, tick.get("changePercent").doubleValue());
        var strength = tick.get("tradeStrengthPercent");
        assertTrue(strength.isNumber());
        assertEquals(135.24, strength.doubleValue());
    }

    @Test void tabsShareUntilLastCloseAndCanReenter() throws Exception {
        var first = new Tab();
        var second = new Tab();
        first.subscribe(SUB);
        second.subscribe(SUB);
        first.send(UNSUB);
        first.next("unsubscribed");
        provider.advance(Duration.ofSeconds(1));
        assertEquals("READY", second.next("status").at("/data/book").asString());
        second.next("book");
        var trade = second.next("trade");
        assertEquals("REPLAY", trade.path("source").asString());
        assertEquals(DAY.toString(), trade.path("tradingDay").asString());
        assertEquals(OPEN.plusSeconds(1).toString(), trade.at("/data/receivedAt").asString());
        assertEquals("FRESH", second.next("status").at("/data/trade").asString());
        first.send(SUB);
        var rejoined = first.next("subscribed");
        assertEquals(3, rejoined.path("revision").asInt());
        assertEquals(OPEN.plusSeconds(1).toString(), rejoined.at("/data/latestTrade/receivedAt").asString());
        assertEquals("FRESH", rejoined.at("/data/latestTrade/freshness").asString());
        first.next("status");
        first.next("book");
        first.next("history");
        handler.afterConnectionClosed(second.socket, CloseStatus.NORMAL);
        verify(second.socket, timeout(3000)).close(any());
        provider.advance(Duration.ofSeconds(1));
        first.next("trade");
        handler.handleTransportError(first.socket, new java.io.IOException());
        verify(first.socket, timeout(3000)).close(any());
        provider.advance(Duration.ofSeconds(1));
        assertEquals(3, published.size());
    }

    @Test void sameLiveMarketFansOutWithinOneAccountOnlyAndRetiresEmptyRoutes() throws Exception {
        handler.close();
        var chart = mock(KisChartSubscription.class);
        when(chart.view()).thenReturn(new KisChartSubscription.View(MarketKey.Venue.KRX,
                KisChartSubscription.BookState.WAITING, Optional.empty()));
        when(chart.accepts(any(MarketEvent.Trade.class))).thenReturn(true);
        handler = new MarketWebSocket(principal -> Optional.of(new MarketAccess.Scope(
                principal.getName().equals("other") ? 55 : 42, TRADES.source(), DAY, provider.clock(),
                10000, market -> chart, history, authorized::get)));
        var first = new Tab();
        var second = new Tab();
        var other = new Tab("other", "");
        other.next("connected");
        first.subscribe(SUB);
        second.subscribe(SUB);
        other.subscribe(SUB);
        assertEquals(2, handler.activeRoutes());
        handler.quote(trade(0, 101, 1));
        for (var same : List.of(first, second)) {
            assertEquals(101, same.next("trade").at("/data/tick/price").asLong());
            same.next("status");
        }
        handler.quote(trade(new SubscriptionKey(55L, SAMSUNG, Channel.TRADE), 1, 0, 202, 1, LIVE));
        assertEquals(202, other.next("trade").at("/data/tick/price").asLong());
        other.next("status");
        first.send(UNSUB);
        first.next("unsubscribed");
        assertEquals(2, handler.activeRoutes());
        second.send(UNSUB);
        second.next("unsubscribed");
        assertEquals(1, handler.activeRoutes());
        handler.afterConnectionClosed(other.socket, CloseStatus.NORMAL);
        assertEquals(0, handler.activeRoutes());
    }

    @Test void logoutAndResubscriptionDoNotClearAnotherAccountsQuotes() throws Exception {
        handler.close();
        try (var other = new ReplayMarketProvider(temp.resolve("synthetic.jsonl"), 55,
                new Policy(5000, 10000, 90000, 12000), event -> handler.quote((MarketEvent) event))) {
            handler = new MarketWebSocket(user -> switch (user.getName()) {
                case "allowed" -> Optional.of(new MarketAccess.Scope(42, REPLAY, DAY, provider.clock(),
                        10000, provider::openChart, history, authorized::get));
                case "other" -> Optional.of(new MarketAccess.Scope(55, REPLAY, DAY, other.clock(),
                        10000, other::openChart, history, () -> true));
                default -> Optional.empty();
            });
            var a = new Tab();
            var b = new Tab("other", "");
            b.next("connected");
            a.subscribe(SUB);
            b.subscribe(SUB);
            provider.advance(Duration.ofSeconds(1));
            a.next("status");
            a.next("book");
            a.next("trade");
            a.next("status");
            // A command in the same writer queue fences all earlier callbacks from account 42.
            b.send("{\"type\":\"history\",\"before\":\"10:00\"}");
            b.next("history");
            other.advance(Duration.ofSeconds(1));
            b.next("status");
            b.next("book");
            b.next("trade");
            b.next("status");
            authorized.set(false);
            a.send(SUB);
            verify(a.socket, timeout(3000)).close(CloseStatus.POLICY_VIOLATION);
            other.advance(Duration.ofSeconds(1));
            assertEquals(12, b.next("trade").at("/data/tick/cumulativeVolume").asLong());
            authorized.set(true);
            var renewed = new Tab();
            renewed.send(SUB);
            renewed.next("subscribed");
            renewed.next("status");
            renewed.next("history");
            other.advance(Duration.ofSeconds(1));
            assertEquals(13, b.next("trade").at("/data/tick/cumulativeVolume").asLong());
            renewed.send(UNSUB);
            renewed.next("unsubscribed");
            verify(b.socket, never()).close(any());
        }
    }

    @Test void dropsWrongScopeSourceGenerationSymbolAndVenue() throws Exception {
        var tab = new Tab();
        tab.subscribe(SUB);
        provider.advance(Duration.ofSeconds(1));
        tab.next("status");
        tab.next("book");
        tab.next("trade");
        tab.next("status");
        handler.quote(trade(0, 100, 1));
        handler.quote(trade(new SubscriptionKey(55L, SAMSUNG, Channel.TRADE, REPLAY), 1, 0, 100, 1, LIVE));
        handler.quote(trade(KEY, 999, 0, 100, 1, LIVE));
        tab.subscribe(SUB.replace("KRX", "NXT"));
        provider.advance(Duration.ofSeconds(1));
        assertEquals(3, published.size());
        tab.subscribe(SUB.replace("005930", "000660"));
        handler.quote(published.getLast());
        tab.send(UNSUB);
        tab.next("unsubscribed");
    }

    @Test void failedSubscriptionLeavesSocketOpen() throws Exception {
        provider.advance(Duration.ofSeconds(30));
        var tab = new Tab();
        tab.send(SUB);
        assertEquals("SUBSCRIPTION_UNAVAILABLE", tab.next("error").at("/data/code").asString());
        tab.send(UNSUB);
        tab.next("unsubscribed");
    }

    @Test void delayedTradeDoesNotRestartTheDisplayFreshnessWindow() throws Exception {
        var tab = new Tab();
        tab.subscribe(SUB);
        provider.advance(Duration.ofSeconds(1));
        tab.next("status");
        tab.next("book");
        tab.next("trade");
        tab.next("status");
        provider.advance(Duration.ofSeconds(2));
        tab.next("trade");
        tab.next("trade");
        provider.advance(Duration.ofSeconds(7));
        assertEquals("FRESH", tab.next("status").at("/data/trade").asString());
        var old = trade(KEY, published.getLast().generation(), 0, 100, 1, LIVE);
        handler.quote(new MarketEvent.Trade(KEY, old.generation(), provider.clock().instant(), LIVE, old.tick()));
        assertEquals("STALE", tab.next("trade").at("/data/freshness").asString());
        assertEquals("STALE", tab.next("status").at("/data/trade").asString());
    }

    @Test void silenceExpiresQuotesAndGapMarksRecovery() throws Exception {
        var tab = new Tab();
        tab.subscribe(SUB);
        provider.advance(Duration.ofSeconds(1));
        tab.next("status");
        tab.next("book");
        tab.next("trade");
        tab.next("status");
        provider.advance(Duration.ofSeconds(2));
        tab.next("trade");
        tab.next("trade");
        provider.advance(Duration.ofSeconds(11));
        var stale = tab.next("status");
        assertEquals("STALE", stale.at("/data/trade").asString());
        assertEquals("STALE", stale.at("/data/book").asString());
        assertEquals(OPEN.plusSeconds(3).toString(), stale.at("/data/lastTradeReceivedAt").asString());
        assertEquals(OPEN.toString(), stale.at("/data/lastBookReceivedAt").asString());
        handler.gap(new MarketGap(KEY, 1, provider.clock().instant()));
        tab.next("gap");
        var gap = tab.next("status");
        assertEquals("RECOVERING", gap.at("/data/trade").asString());
        assertEquals(stale.at("/data/lastTradeReceivedAt"), gap.at("/data/lastTradeReceivedAt"));
        assertEquals(stale.at("/data/lastBookReceivedAt"), gap.at("/data/lastBookReceivedAt"));
        tab.send(SUB.replace("KRX", "NXT"));
        tab.next("subscribed");
        var next = tab.next("status");
        assertTrue(next.at("/data/lastTradeReceivedAt").isNull());
        assertTrue(next.at("/data/lastBookReceivedAt").isNull());
    }

    @Test void historyUsesExclusiveCursorAndRejectsForeignRows() throws Exception {
        history = (market, before, limit) -> List.of(new MinuteCandle(SAMSUNG,
                before.orElse(LocalTime.NOON).minusMinutes(1), 100, 101, 99, 100, 1, MinuteCandle.State.CONFIRMED));
        var tab = new Tab();
        tab.subscribe(SUB);
        tab.send("{\"type\":\"history\",\"before\":\"10:00\"}");
        assertEquals("09:59:00", tab.next("history").at("/data/candles/0/start").asString());
        tab.send(SUB.replace("KRX", "NXT"));
        tab.next("subscribed");
        tab.next("status");
        assertEquals("HISTORY_UNAVAILABLE", tab.next("error").at("/data/code").asString());
    }
}
