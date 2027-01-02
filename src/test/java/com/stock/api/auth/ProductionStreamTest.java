package com.stock.api.auth;

import com.stock.api.kis.KisCredentials;
import com.stock.api.kis.MockKisConfig;
import com.stock.api.market.kiwoom.KiwoomCollector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@DirtiesContext
@ActiveProfiles({"prod", "google"})
@Import({MockKisConfig.class, MarketSessionTest.LoginFixture.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "MARKET_EXECUTIONS_ENABLED=false", "KIS_TOKEN_REFRESH_ENABLED=false", "MARKET_COLLECTOR_ENABLED=true",
        "MARKET_SERVER_SHARING_ENABLED=true", "ORDERS_LIVE_ENABLED=false", "orders.live.recovery-initial-delay=3600000",
        "MARKET_WEBSOCKET_PING_SECONDS=1", "LIVE_NOTIFICATIONS_STREAM_TIMEOUT_MS=3500"
})
class ProductionStreamTest {
    @LocalServerPort int port;
    @Autowired MockKisConfig.Stub kis;
    @Autowired BrokerAccountService accounts;
    @Autowired JdbcTemplate db;
    @MockitoBean KiwoomCollector collector;

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
    }

    @Test @org.junit.jupiter.api.Timeout(30)
    void idleSocketSurvivesSseTimeoutAndReconnectUntilLogout() throws Exception {
        when(collector.status()).thenAnswer(call -> {
            var now = Instant.now();
            return new KiwoomCollector.Status(1, now.atZone(ZoneId.of("Asia/Seoul")).toLocalDate(),
                    KiwoomCollector.Phase.IDLE, now, null, null);
        });
        long owner = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        try (var client = HttpClient.newHttpClient()) {
            kis.reset();
            kis.reply(MockKisConfig.TOKEN);
            kis.reply(MockKisConfig.EMPTY);
            long id = accounts.connect(owner, new KisCredentials("REAL", "fixture-key", "fixture-secret",
                    "00123456", "01", "fixture")).accountId();
            kis.reset();
            var login = client.send(request("/_test/session/" + owner + "/true")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(200, login.statusCode());
            String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
            var pings = new CountDownLatch(2);
            var closed = new CompletableFuture<Integer>();
            var ws = client.newWebSocketBuilder().header("Cookie", cookie)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws/market"), new WebSocket.Listener() {
                        @Override public CompletionStage<?> onPing(WebSocket socket, ByteBuffer payload) {
                            pings.countDown();
                            return WebSocket.Listener.super.onPing(socket, payload);
                        }
                        @Override public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
                            closed.complete(code);
                            return null;
                        }
                    }).get(5, TimeUnit.SECONDS);
            try {
                var stream = request("/api/accounts/" + id + "/live-notifications/stream").header("Cookie", cookie);
                var first = client.sendAsync(stream.build(), HttpResponse.BodyHandlers.ofString());
                assertTrue(pings.await(6, TimeUnit.SECONDS));
                var response = first.get(8, TimeUnit.SECONDS);
                assertEquals(200, response.statusCode());
                assertTrue(response.body().contains(":connected"));
                assertFalse(closed.isDone());
                var second = client.send(stream.header("Last-Event-ID", "0").build(), HttpResponse.BodyHandlers.ofLines());
                try (var lines = second.body()) {
                    assertEquals(200, second.statusCode());
                    var events = lines.iterator();
                    assertEquals(":connected", events.next());
                    var logout = client.send(request("/_test/logout").header("Cookie", cookie)
                            .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
                    assertEquals(200, logout.statusCode());
                    assertEquals(1008, closed.get(5, TimeUnit.SECONDS));
                    events.forEachRemaining(line -> assertFalse(line.startsWith("id:")));
                }
                assertTrue(kis.requests.isEmpty());
            } finally {
                ws.abort();
            }
        } finally {
            for (var account : accounts.list(owner)) accounts.disconnect(owner, account.accountId());
            db.update("DELETE FROM broker_accounts WHERE user_id=?", owner);
            db.update("DELETE FROM users WHERE id=?", owner);
        }
    }
}
