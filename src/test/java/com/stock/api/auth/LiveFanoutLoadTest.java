package com.stock.api.auth;

import com.stock.api.kis.*;
import com.stock.api.market.stream.MarketEvent;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Distinct HTTP logins and real client sockets, with only the upstream KIS connection simulated. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "market.websocket.enabled=true", "market.server.sharing-enabled=true",
        "market.server.app-key=server", "market.server.app-secret=secret"})
@ActiveProfiles("local")
@Import({MockKisConfig.class, MarketSessionTest.LoginFixture.class, LiveFanoutLoadTest.Counts.class})
class LiveFanoutLoadTest {
    static final int USERS = 96, TICKS = 40;
    @LocalServerPort int port;
    @Autowired MockKisConfig.Stub broker;
    @Autowired ObjectMapper json;
    @Autowired Counts counts;
    @MockitoBean KisMarketClient market;
    @MockitoBean KisAccountResolver accounts;

    @TestConfiguration(proxyBeanMethods = false)
    static class Counts {
        final AtomicInteger trades = new AtomicInteger();
        @EventListener public void trade(MarketEvent.Trade event) { trades.incrementAndGet(); }
    }

    record Frame(long at, String text) {}

    final class Viewer implements WebSocket.Listener {
        private final BlockingQueue<Frame> inbox = new LinkedBlockingQueue<>();
        private final StringBuilder fragments = new StringBuilder();
        private final CompletableFuture<Integer> closed = new CompletableFuture<>();
        WebSocket socket;
        String cookie;

        void connect(HttpClient http, int id) throws Exception {
            var endpoint = "127.0.0.1:" + port;
            var request = HttpRequest.newBuilder(URI.create("http://" + endpoint + "/_test/session/" + id + "/true"))
                    .timeout(Duration.ofSeconds(12)).POST(HttpRequest.BodyPublishers.noBody()).build();
            var response = http.send(request, HttpResponse.BodyHandlers.discarding());
            assertEquals(200, response.statusCode());
            cookie = response.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
            socket = http.newWebSocketBuilder().header("Cookie", cookie).connectTimeout(Duration.ofSeconds(15))
                    .buildAsync(URI.create("ws://" + endpoint + "/ws/market"), this).get(18, SECONDS);
            expect("connected");
            socket.sendText("""
                    {"type":"subscribe","symbol":"000660","venue":"KRX"}""", true).join();
            expect("subscribed");
            expect("history");
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence part, boolean last) {
            fragments.append(part);
            if (last) {
                inbox.add(new Frame(System.nanoTime(), fragments.toString()));
                fragments.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            closed.complete(status);
            return null;
        }

        Frame expect(String type) throws Exception {
            while (true) {
                var frame = inbox.poll(10, SECONDS);
                assertNotNull(frame, "Missing " + type);
                var node = json.readTree(frame.text());
                assertEquals("LIVE", node.path("source").asString());
                assertFalse(frame.text().contains("accountId") || frame.text().contains("secret"));
                var actual = node.path("type").asString();
                if (actual.equals(type)) return frame;
                assertTrue(actual.equals("status") || actual.equals("candle"), frame::text);
            }
        }

        long tick(int volume) throws Exception {
            var frame = expect("trade");
            var event = json.readTree(frame.text());
            assertEquals("000660", event.at("/data/tick/symbol").asString());
            assertEquals("KRX", event.at("/market/venue").asString());
            assertEquals(volume, event.at("/data/tick/cumulativeVolume").asLong());
            return frame.at();
        }
    }

    @Test void manyMembersWithoutTradingAccountsShareExactlyOneHynixSubscriptionPerChannel() throws Exception {
        var uplink = new MockMarketUplink(market);
        broker.reply(MockKisConfig.TOKEN);
        var viewers = new ArrayList<Viewer>();
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new ArrayList<Future<Void>>();
            for (int i = 1; i <= USERS; i++) {
                var viewer = new Viewer();
                viewers.add(viewer);
                int user = i;
                ready.add(workers.submit(() -> { viewer.connect(http, user); return null; }));
            }
            for (var login : ready) login.get(30, SECONDS);
            assertEquals(USERS, viewers.stream().map(v -> v.cookie).distinct().count());
            uplink.acknowledgeHynix();
            var sent = new long[TICKS];
            for (int i = 0; i < TICKS; i++) {
                sent[i] = System.nanoTime();
                uplink.trade(101 + i);
            }
            var latencies = new ArrayList<Long>();
            for (var viewer : viewers)
                for (int i = 0; i < TICKS; i++) latencies.add(viewer.tick(101 + i) - sent[i]);
            latencies.sort(null);
            assertEquals(TICKS, counts.trades.get());
            assertEquals(USERS * TICKS, latencies.size());
            assertEquals(1, broker.requests.size());
            assertTrue(broker.requests.getFirst().contains("server"));
            verifyNoInteractions(accounts);
            uplink.verifyShared();

            var logout = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/_test/logout"))
                    .header("Cookie", viewers.getFirst().cookie).POST(HttpRequest.BodyPublishers.noBody()).build();
            assertEquals(200, http.send(logout, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(1008, viewers.getFirst().closed.get(5, SECONDS));
            uplink.trade(101 + TICKS);
            for (var viewer : viewers.subList(1, USERS)) {
                viewer.tick(101 + TICKS);
                viewer.socket.sendText("{\"type\":\"unsubscribe\"}", true).join();
                viewer.expect("unsubscribed");
            }
            uplink.verifyClosed();
            assertEquals(TICKS + 1, counts.trades.get());
            System.out.printf(Locale.ROOT,
                    "LIVE_FANOUT sessions=%d upstream=1 channels=4 ticks=%d deliveries=%d afterLogout=%d p50=%.2fms p95=%.2fms max=%.2fms%n",
                    USERS, TICKS, latencies.size(), USERS-1, latencies.get(latencies.size()/2)/1e6,
                    latencies.get((int) Math.ceil(latencies.size() * .95) - 1)/1e6, latencies.getLast()/1e6);
        } finally {
            for (var viewer : viewers) if (viewer.socket != null) viewer.socket.abort();
            http.shutdownNow();
        }
    }
}
