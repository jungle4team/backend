package com.stock.api.market.web;

import com.stock.api.kis.SyntheticMarket;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.stream.MarketCandle;
import com.stock.api.market.stream.MarketEvent;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLongArray;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** Real loopback sockets with distinct guest principals. Market time is driven by the test. */
@ActiveProfiles("demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"market.websocket.enabled=true", "demo.market.autoplay=false"})
@Import(MarketFanoutLoadTest.Counts.class)
class MarketFanoutLoadTest {
    private static final int VIEWERS = 96, STEPS = 60;
    private static final ObjectMapper JSON = new ObjectMapper();

    @TestConfiguration(proxyBeanMethods = false)
    static class Counts {
        int trades, books, candles, hynixKrx;
        @EventListener public void tick(MarketEvent.Trade tick) {
            trades++;
            if ("000660".equals(tick.tick().symbol()) && tick.key().market().venue() == Venue.KRX) hynixKrx++;
        }
        @EventListener public void book(MarketEvent.Book book) { books++; }
        @EventListener public void candle(MarketCandle bar) { candles++; }
    }

    @LocalServerPort int port;
    @Autowired MarketWebSocket handler;
    @Autowired SyntheticMarket market;
    @Autowired Counts counts;
    @Autowired ApplicationContext context;
    private final AtomicLongArray sent = new AtomicLongArray(STEPS);

    private class Viewer implements WebSocket.Listener {
        final String symbol;
        final Venue venue;
        final StringBuilder fragments = new StringBuilder();
        final BlockingQueue<Frame> inbox = new LinkedBlockingQueue<>();
        WebSocket socket;

        Viewer(int i) {
            symbol = i % 2 == 0 ? "000660" : "005930";
            venue = Venue.values()[i % 3];
        }

        void connect(HttpClient http) {
            socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15))
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws/market"), this).join();
            socket.sendText("""
                    {"type":"subscribe","symbol":"%s","venue":"%s"}
                    """.formatted(symbol, venue), true).join();
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            fragments.append(data);
            if (last) {
                inbox.add(new Frame(System.nanoTime(), fragments.toString()));
                fragments.setLength(0);
            }
            ws.request(1);
            return null;
        }

        Frame take() throws InterruptedException {
            var frame = inbox.poll(15, SECONDS);
            assertNotNull(frame, "Missing data for " + symbol + "/" + venue);
            return frame;
        }

        JsonNode check(Frame frame) {
            var json = JSON.readTree(frame.payload());
            assertEquals("REPLAY", json.path("source").asString());
            assertFalse(frame.payload().contains("accountId"));
            var type = json.path("type").asString();
            if (!type.equals("connected") && !type.equals("unsubscribed")) {
                assertEquals(symbol, json.at("/market/symbol").asString());
                assertEquals(venue.name(), json.at("/market/venue").asString());
                assertEquals(1, json.path("revision").asInt());
            }
            return json;
        }

        void ready() throws InterruptedException {
            for (var type : List.of("connected", "subscribed", "status", "history"))
                assertEquals(type, check(take()).path("type").asString());
        }

        void measure(List<Long> latency) throws InterruptedException {
            long trade = 0, candle = 0, books = 0;
            while (true) {
                var frame = take();
                var json = check(frame);
                switch (json.path("type").asString()) {
                    case "status" -> { }
                    case "book" -> {
                        books++;
                        assertEquals(symbol, json.at("/data/book/symbol").asString());
                    }
                    case "trade" -> {
                        assertEquals(symbol, json.at("/data/tick/symbol").asString());
                        assertEquals(++trade, json.at("/data/tick/cumulativeVolume").asLong());
                        int step = (int) (venue == Venue.INTEGRATED ? trade - 1 :
                                2 * (trade - 1) + (venue == Venue.NXT ? 1 : 0));
                        latency.add(frame.nanos() - sent.get(step));
                    }
                    case "candle" -> {
                        assertEquals(venue.name(), json.at("/data/candle/market/venue").asString());
                        assertEquals(++candle, json.at("/data/candle/volume").asLong());
                    }
                    case "unsubscribed" -> {
                        assertEquals(venue == Venue.INTEGRATED ? STEPS : STEPS / 2, trade);
                        assertEquals(trade, candle);
                        assertTrue(books > 0); // book snapshots may coalesce
                        return;
                    }
                    default -> fail(frame.payload());
                }
            }
        }
    }

    private void sameSymbolBurst(List<Viewer> viewers) throws Exception {
        for (var v : viewers) v.socket.sendText("""
                {"type":"subscribe","symbol":"000660","venue":"KRX"}""", true).join();
        for (var v : viewers) {
            for (var type : List.of("subscribed", "status", "history")) {
                var frame = JSON.readTree(v.take().payload());
                assertEquals(type, frame.path("type").asString());
                assertEquals(3, frame.path("revision").asInt());
            }
        }
        assertEquals(1, handler.activeRoutes());
        int start = counts.hynixKrx;
        for (int i = 0; i < 20; i++) market.step();
        assertEquals(10, counts.hynixKrx - start);
        for (var v : viewers) v.socket.sendText("{\"type\":\"unsubscribe\"}", true).join();
        int delivered = 0;
        for (var v : viewers) {
            long received = 0, candles = 0;
            while (true) {
                var frame = JSON.readTree(v.take().payload());
                var type = frame.path("type").asString();
                if ("unsubscribed".equals(type)) break;
                assertEquals(3, frame.path("revision").asInt());
                assertEquals("000660", frame.at("/market/symbol").asString());
                assertEquals("KRX", frame.at("/market/venue").asString());
                switch (type) {
                    case "trade" -> assertEquals(STEPS/2 + ++received, frame.at("/data/tick/cumulativeVolume").asLong());
                    case "candle" -> assertEquals(++candles, frame.at("/data/candle/volume").asLong());
                    case "status", "book" -> { }
                    default -> fail(frame.toString());
                }
            }
            assertEquals(10, received);
            assertEquals(10, candles);
            delivered += (int) received;
        }
        assertEquals(0, handler.activeRoutes());
        System.out.printf("HOT_SYMBOL viewers=%d routes=1 ticks=%d deliveries=%d%n",
                viewers.size(), counts.hynixKrx - start, delivered);
    }

    private record Frame(long nanos, String payload) {}

    @Test void sixRoutesShareEachPublishedTickAndReleaseAllLeases() throws Exception {
        assertTrue(context.getBeansOfType(DataSource.class).isEmpty());
        var viewers = new ArrayList<Viewer>();
        try (var http = HttpClient.newHttpClient(); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 0; i < VIEWERS; i++) viewers.add(new Viewer(i));
                var started = new ArrayList<Future<?>>();
                for (var v : viewers) started.add(pool.submit(() -> v.connect(http)));
                for (var task : started) task.get(30, SECONDS);
                for (var v : viewers) v.ready();
                assertEquals(6, handler.activeRoutes());
                for (int step = 0; step < STEPS; step++) {
                    sent.set(step, System.nanoTime());
                    market.step();
                    Thread.sleep(10);
                }
                assertEquals(4 * STEPS, counts.trades);
                assertEquals(6 * STEPS, counts.books);
                assertEquals(counts.trades, counts.candles);
                // Each unsubscribe is queued after the last publication in that tab's serial writer.
                for (var v : viewers) v.socket.sendText("{\"type\":\"unsubscribe\"}", true).join();
                var latency = new ArrayList<Long>();
                for (var v : viewers) v.measure(latency);
                assertEquals(0, handler.activeRoutes());
                market.step();
                assertEquals(4 * STEPS, counts.trades);
                assertEquals(VIEWERS / 6 * counts.trades, latency.size());
                latency.sort(null);
                assertTrue(latency.getFirst() >= 0);
                System.out.printf(Locale.ROOT,
                        "FANOUT viewers=%d routes=6 ticks=%d deliveries=%d candles=%d p50=%.2fms p95=%.2fms max=%.2fms%n",
                        VIEWERS, counts.trades, latency.size(), latency.size(), latency.get(latency.size()/2)/1e6,
                        latency.get((int) Math.ceil(latency.size() * .95)-1)/1e6, latency.getLast()/1e6);
                sameSymbolBurst(viewers);
            } finally {
                for (var v : viewers) if (v.socket != null) v.socket.abort();
            }
        }
    }
}
