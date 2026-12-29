package com.stock.api.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.stock.api.kis.*;
import com.stock.api.market.web.MarketAccess;
import jakarta.servlet.http.HttpSession;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.*;

/** Exercise real HTTP session cookies, the upgrade and chart history with no external KIS connection. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"market.websocket.enabled=true", "market.executions.enabled=true",
                "market.server.sharing-enabled=true", "market.server.app-key=server",
                "market.server.app-secret=secret", "server.address=127.0.0.1"})
@ActiveProfiles("local")
@Import({MockKisConfig.class, MarketSessionTest.LoginFixture.class})
class MarketSessionTest {
    @TestConfiguration(proxyBeanMethods = false)
    @RestController
    static class LoginFixture {
        @PostMapping("/_test/session/{id}/{consented}")
        void login(HttpSession session, @PathVariable long id, @PathVariable boolean consented) {
            session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(id, consented));
        }

        @PostMapping("/_test/logout")
        void logout(HttpSession session) { session.invalidate(); }
    }

    @LocalServerPort int port;
    @Autowired MockKisConfig.Stub kis;
    @Autowired SocialUserService users;
    @Autowired BrokerAccountService accounts;
    @Autowired JdbcTemplate db;
    @Autowired MarketAccess access;
    @MockitoBean(answers = Answers.RETURNS_DEEP_STUBS) KisMarketClient market;
    @MockitoBean KisMarketAttachment attachment;
    private long user;
    private final HttpClient browser = browser();

    private static HttpClient browser() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }

    @BeforeEach void setup() {
        kis.reset();
        user = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
    }

    @AfterEach void cleanup() {
        browser.shutdownNow();
        for (var account : accounts.list(user)) accounts.disconnect(user, account.accountId());
        db.update("DELETE FROM broker_accounts WHERE user_id = ?", user);
        db.update("DELETE FROM users WHERE id = ?", user);
    }

    private long link(String suffix) {
        kis.reply(MockKisConfig.TOKEN);
        kis.reply(MockKisConfig.EMPTY);
        return accounts.connect(user, new KisCredentials("REAL", "key" + suffix, "secret",
                "0012345" + suffix, "01", "fixture")).accountId();
    }

    private void post(HttpClient client, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/_test/" + path))
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()).build();
        assertEquals(200, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    private final class Tab implements WebSocket.Listener {
        private final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final WebSocket socket;

        Tab(HttpClient client, String query) throws Exception {
            socket = client.newWebSocketBuilder()
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws/market" + query), this)
                    .get(5, TimeUnit.SECONDS);
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            frames.add(data.toString());
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            closed.complete(status);
            return null;
        }

        void expect(String type) throws Exception {
            for (int i = 0; i < 10; i++) {
                var frame = frames.poll(3, TimeUnit.SECONDS);
                assertNotNull(frame, "missing " + type);
                assertFalse(frame.contains("accountId") || frame.contains("fixture"));
                if (frame.contains("\"type\":\"" + type + "\"")) {
                    assertTrue(frame.contains("\"source\":\"LIVE\""));
                    return;
                }
            }
            fail("missing " + type);
        }

        void stillOpen() throws Exception {
            socket.sendText("""
                    {"type":"unsubscribe"}""", true).join();
            expect("unsubscribed");
        }

        void revoked() throws Exception { assertEquals(1008, closed.get(5, TimeUnit.SECONDS)); }
    }

    private void denied(String query, int status) {
        var failure = assertThrows(ExecutionException.class, () -> new Tab(browser, query));
        var handshake = assertInstanceOf(WebSocketHandshakeException.class, failure.getCause());
        assertEquals(status, handshake.getResponse().statusCode());
    }

    @Test void rejectsSpoofingAndAllowsQuotesWithoutSelectingAPersonalAccount() throws Exception {
        assertTrue(access.authorize(() -> Long.toString(user)).isEmpty());
        denied("", 401);
        post(browser, "session/" + user + "/false");
        denied("", 403);
        post(browser, "session/" + user + "/true");
        denied("?accountId=1", 400);
        var first = new Tab(browser, "");
        first.expect("connected");
        link("1");
        link("2");
        var second = new Tab(browser, "");
        second.expect("connected");
        first.stillOpen();
        second.stillOpen();
        first.socket.abort();
        second.socket.abort();
    }

    @Test void sharesAccountAcrossLoginsAndRevokesOnlyTheExpiredLoginUntilDisconnect() throws Exception {
        long account = link("1");
        var other = browser();
        try {
            post(browser, "session/" + user + "/true");
            post(other, "session/" + user + "/true");
            var first = new Tab(browser, "");
            first.expect("connected");
            var second = new Tab(other, "");
            second.expect("connected");
            var active = ArgumentCaptor.forClass(BooleanSupplier.class);
            verify(attachment).attach(eq(user), eq(account), any(), eq("fixture"), active.capture());
            post(browser, "logout");
            first.revoked();
            assertTrue(active.getValue().getAsBoolean());
            second.socket.sendText("""
                    {"type":"subscribe","symbol":"005930","venue":"KRX"}
                    """, true).join();
            second.expect("subscribed");
            second.expect("history");
            accounts.disconnect(user, account);
            assertFalse(active.getValue().getAsBoolean());
            second.stillOpen();
            second.socket.abort();
        } finally {
            other.shutdownNow();
        }
    }

    @Test void replacingCredentialsRetiresOnlyThePrivateSocket() throws Exception {
        long account = link("1");
        post(browser, "session/" + user + "/true");
        var first = new Tab(browser, "");
        first.expect("connected");
        var old = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(attachment).attach(eq(user), eq(account), any(), eq("fixture"), old.capture());
        kis.reply(MockKisConfig.TOKEN);
        kis.reply(MockKisConfig.EMPTY);
        long next = accounts.connect(user, new KisCredentials("REAL", "new-key", "new-secret",
                "00123451", "01", "new-hts")).accountId();
        assertEquals(account, next);
        assertFalse(old.getValue().getAsBoolean());
        first.stillOpen();
        first.socket.abort();
        var second = new Tab(browser, "");
        second.expect("connected");
        verify(attachment).attach(eq(user), eq(account), any(), eq("new-hts"), any());
        second.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        second.closed.get(5, TimeUnit.SECONDS);
    }

    @Test void replacingLoginAndClosingLastTabReleaseTheProvider() throws Exception {
        long account = link("1");
        post(browser, "session/" + user + "/true");
        var first = new Tab(browser, "");
        first.expect("connected");
        post(browser, "session/" + user + "/true");
        first.revoked();
        var second = new Tab(browser, "");
        second.expect("connected");
        var active = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(attachment, times(2)).attach(eq(user), eq(account), any(), eq("fixture"), active.capture());
        assertFalse(active.getAllValues().getFirst().getAsBoolean());
        second.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        second.closed.get(5, TimeUnit.SECONDS);
        for (int i = 0; i < 100 && active.getValue().getAsBoolean(); i++) Thread.sleep(20);
        assertFalse(active.getValue().getAsBoolean());
    }
}
