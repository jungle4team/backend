package com.stock.api.kis;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.kis.ratelimit.KisRestExecutor;
import com.stock.api.kis.ratelimit.KisRestTransport;
import com.stock.api.order.guard.LiveOrderSender;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.kis.KisOrderAdapter;
import com.stock.api.order.port.OrderGateway.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(15)
class KisOrderHttpTest {
    @Test void diagnosticsDistinguishTimeoutAndBrokerLimitsWithoutPayloads() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(KisOrderHttp.class);
        var sink = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        sink.start();
        logger.addAppender(sink);
        try {
            long start = System.nanoTime();
            KisOrderHttp.diagnostic("TTTC0011U", start, 0, "12345678", "TRANSPORT",
                    new java.util.concurrent.CompletionException(new java.net.http.HttpConnectTimeoutException("secret")));
            KisOrderHttp.diagnostic("TTTC0011U", start, 0, null, "TRANSPORT", new java.net.http.HttpTimeoutException("secret"));
            var rate = assertThrows(com.stock.api.kis.ratelimit.KisRestExecutor.RateLimited.class,
                    () -> com.stock.api.kis.ratelimit.KisRestExecutor.RateLimited.check(500, "EGW00215"));
            KisOrderHttp.diagnostic("TTTC0011U", start, 0, null, "TRANSPORT", rate);
            assertTrue(sink.list.get(0).getFormattedMessage().contains("stage=CONNECT_TIMEOUT"));
            assertTrue(sink.list.get(1).getFormattedMessage().contains("stage=RESPONSE_TIMEOUT"));
            assertTrue(sink.list.get(2).getFormattedMessage().contains("stage=RATE_LIMIT http=500 msg_cd=EGW00215"));
            for (var event : sink.list) {
                assertNull(event.getThrowableProxy());
                assertFalse(event.getFormattedMessage().matches(".*(secret|12345678).*"));
            }
        } finally {
            logger.detachAppender(sink);
            sink.stop();
        }
    }

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-24T01:20:00Z"), ZoneOffset.UTC);
    private static final LocalDate DAY = LocalDate.now(CLOCK);
    private static final BrokerAccount ACCOUNT = new BrokerAccount(12);
    private static final KisCredentials INPUT = new KisCredentials("REAL", "fake", "fake", "12345678", "01", "fake");
    private static final KisGateway.Token TOKEN = new KisGateway.Token("fake", CLOCK.instant().plusSeconds(60));
    private final ObjectMapper json = new ObjectMapper();
    private final KisRestExecutor executor = new KisRestExecutor(Map.of("mock", new KisRestExecutor.Policy(
            1, Duration.ofMillis(40), 10, Duration.ofMillis(100))));
    private final KisRestTransport rest = new KisRestTransport(executor, "mock");
    private record Call(String transaction, String continuation, String path, String authorization, JsonNode body) {}
    private record Page(int status, String continuation, String body) {}
    private final Queue<Call> calls = new ConcurrentLinkedQueue<>();
    private final Queue<Page> responses = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private int port;

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                calls.add(new Call(headers.getFirst("tr_id"),headers.getFirst("tr_cont"),
                        exchange.getRequestURI().toString(), headers.getFirst("authorization"),
                        json.readTree(exchange.getRequestBody().readAllBytes())));
                var page = responses.remove();
                var body = page.body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("tr_cont", page.continuation);
                exchange.sendResponseHeaders(page.status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
    }

    @AfterEach void stop() {
        server.stop(0);
        executor.close();
    }

    private static Key key() { return new Key(ACCOUNT, UUID.randomUUID()); }

    private void accepted(int number) {
        responses.add(new Page(200, "", """
                {"rt_cd":"0","msg_cd":"OK","output":{"KRX_FWDG_ORD_ORGNO":"00031","ODNO":"%010d"}}
                """.formatted(number)));
    }

    private static final String ROW = """
            {"ord_gno_brno":"00031","odno":"0000000001","excg_id_dvsn_cd":"KRX","psbl_qty":"2"}
            """;

    private void page(String continuation, String row) {
        responses.add(new Page(200, continuation, """
                {"rt_cd":"0","output":[%s],"ctx_area_fk100":"a ","ctx_area_nk100":"b+c"}
                """.formatted(row)));
    }

    @Test void authenticatedChannelSharesAdapterAndDoesNotResubmitAmbiguousOrders() {
        var accounts = mock(KisAccountResolver.class);
        var vault = mock(KisVault.class);
        var tokens = mock(KisTokenProvider.class);
        var owner = new KisVault.Owner(9, UUID.randomUUID());
        when(accounts.requireOwnedAccount(9, 12)).thenReturn(new KisAccountResolver.Authorized(owner, null));
        when(vault.open(owner, null)).thenReturn(INPUT);
        when(tokens.get(9, 12, INPUT)).thenReturn(TOKEN);
        accepted(1);
        responses.add(new Page(200,"","{\"rt_cd\":\"1\",\"msg_cd\":\"DENY\"}"));
        responses.add(new Page(503,"","{\"rt_cd\":\"0\"}"));
        try (var factory = new KisOrderChannels(accounts,vault,tokens,json,CLOCK,Set.of("DENY"),rest,port)) {
            LiveOrderSender sender = factory.forUser(9);
            var buy = new LimitOrder(key(),"0001A0",DAY,Side.BUY,10000,3);
            var sell = new LimitOrder(key(),"005930",DAY,Side.SELL,10000,1);
            var unknown = new LimitOrder(key(),"005930",DAY,Side.BUY,10000,1);
            Object monitor;
            try (var first = sender.channel(ACCOUNT)) {
                monitor = first.monitor();
                assertThrows(IllegalStateException.class, () -> first.send().apply(buy));
                synchronized (first.monitor()) {
                    first.prepare().run();
                    var ack = assertInstanceOf(LiveOrderSender.Accepted.class, first.send().apply(buy));
                    assertEquals("0000000001", ack.orderNumber());
                }
            }
            try (var second = sender.channel(ACCOUNT)) {
                assertSame(monitor, second.monitor());
                synchronized (monitor) {
                    second.prepare().run();
                    assertInstanceOf(LiveOrderSender.Rejected.class, second.send().apply(sell));
                }
            }
            for (int i=0;i<2;i++) {
                try (var c=sender.channel(ACCOUNT)) {
                    synchronized (c.monitor()) {
                        c.prepare().run();
                        assertThrows(OutcomeUnknown.class, () -> c.send().apply(unknown));
                    }
                }
            }
        }
        assertEquals(3, calls.size());
        var buy = calls.remove();
        assertEquals("TTTC0012U",buy.transaction);
        assertEquals("Bearer fake",buy.authorization);
        assertEquals("12345678",buy.body.path("CANO").asString());
        assertEquals("01",buy.body.path("ACNT_PRDT_CD").asString());
        assertEquals("0001A0",buy.body.path("PDNO").asString());
        assertEquals("TTTC0011U",calls.remove().transaction);
    }

    @Test void replacedCredentialsReleaseReservationWithoutSubmission() {
        var accounts = mock(KisAccountResolver.class);
        var vault = mock(KisVault.class);
        var tokens = mock(KisTokenProvider.class);
        var owner = new KisVault.Owner(9, UUID.randomUUID());
        when(accounts.requireOwnedAccount(9, 12)).thenReturn(new KisAccountResolver.Authorized(owner, null));
        var replacement = new KisCredentials("REAL", "changed", "fake", "12345678", "01", "fake");
        when(vault.open(owner, null)).thenReturn(INPUT, replacement);
        when(tokens.get(9, 12, INPUT)).thenReturn(TOKEN);
        try (var factory = new KisOrderChannels(accounts, vault, tokens, json, CLOCK, Set.of(), rest, port)) {
            try (var channel = factory.forUser(9).channel(ACCOUNT)) {
                synchronized (channel.monitor()) {
                    assertThrows(IllegalStateException.class, channel.prepare()::run);
                }
            }
            assertTrue(calls.isEmpty());
            rest.reserveOrder(Duration.ofSeconds(1), Duration.ofSeconds(2)).close();
        }
    }

    @Test void marketAndChangesUseCompleteRemainingQuantityAndRefuseDuplicateMatches() {
        var grant = new ThreadLocal<KisOrderHttp.Grant>();
        try (var http = HttpClient.newHttpClient()) {
            var wire = new KisOrderHttp(ACCOUNT,CLOCK,http,json,rest,grant::get,port);
            var adapter = new KisOrderAdapter(ACCOUNT,CLOCK,wire,Set.of());
            Key original = key();
            accepted(1);
            page("M",ROW); page("D",ROW);
            page("F",""); page("E",ROW); accepted(2);
            page("D",ROW.replace("\"2\"","\"1\"")); accepted(3);
            List<KisOrder> commands = List.of(
                    new KisOrder.Cash(original,DAY,"005930",Side.SELL,KisOrder.Market.INSTANCE,4),
                    new KisOrder.Cancel(key(),DAY,original,1),
                    new KisOrder.Revise(key(),DAY,original,new KisOrder.Limit(12000),1),
                    new KisOrder.Cancel(key(),DAY,original,1));
            for (var cmd : commands) {
                boolean change = cmd instanceof KisOrder.Change;
                try (var permit = change ? null : rest.reserveOrder(Duration.ofSeconds(1),Duration.ofSeconds(2))) {
                    grant.set(change ? KisOrderHttp.Grant.change(INPUT,TOKEN) : new KisOrderHttp.Grant(INPUT,TOKEN,permit));
                    if (cmd == commands.get(1)) assertThrows(IllegalStateException.class, () -> adapter.submit(cmd));
                    else assertInstanceOf(KisOrderAdapter.Accepted.class,adapter.submit(cmd));
                } finally { grant.remove(); }
            }
        }
        var cash = calls.remove();
        assertEquals("01",cash.body.path("ORD_DVSN").asString());
        assertEquals("0",cash.body.path("ORD_UNPR").asString());
        for (int i=0;i<4;i++) {
            var read = calls.remove();
            assertEquals("TTTC0084R",read.transaction);
            if (i%2==1) {
                assertEquals("N",read.continuation);
                assertTrue(read.path.contains("CTX_AREA_NK100=b%2Bc"));
            }
        }
        var revise = calls.remove();
        assertEquals("TTTC0013U",revise.transaction);
        assertEquals("01",revise.body.path("RVSE_CNCL_DVSN_CD").asString());
        assertEquals("N",revise.body.path("QTY_ALL_ORD_YN").asString());
        assertEquals("TTTC0084R",calls.remove().transaction);
        var cancel = calls.remove();
        assertEquals("02",cancel.body.path("RVSE_CNCL_DVSN_CD").asString());
        assertEquals("Y",cancel.body.path("QTY_ALL_ORD_YN").asString());
        assertTrue(calls.isEmpty());
    }
}
