package com.stock.api.kis;

import com.stock.api.kis.ratelimit.KisRestExecutor;
import com.stock.api.kis.ratelimit.KisRestTransport;
import java.time.Duration;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.*;

@TestConfiguration(proxyBeanMethods = false)
public class MockKisConfig {
    public static final String TOKEN = """
            {"access_token":"sample-token","access_token_token_expired":"2099-01-01 00:00:00"}
            """;
    public static final String EMPTY = """
            {"rt_cd":"0","output1":[],"output2":[{"dnca_tot_amt":"123456","prvs_rcdl_excc_amt":"0",
            "tot_evlu_amt":"0","nass_amt":"0","pchs_amt_smtl_amt":"0",
            "evlu_amt_smtl_amt":"0","evlu_pfls_smtl_amt":"0"}]}
            """;

    public static KisTokenProvider tokenExpiringAt(java.time.Instant expiry) {
        var tokens = mock(KisTokenProvider.class);
        when(tokens.get(anyLong(), anyLong(), any(KisCredentials.class)))
                .thenReturn(new KisGateway.Token("test-token", expiry));
        return tokens;
    }

    public static class Stub implements AutoCloseable {
        private record Reply(int status, Supplier<String> body, String continuation) {}
        private final LinkedBlockingQueue<Reply> replies = new LinkedBlockingQueue<>();
        public final List<String> requests = new CopyOnWriteArrayList<>();
        private final HttpServer server;
        private final KisRestExecutor queue = new KisRestExecutor(java.util.Map.of("local",
                new KisRestExecutor.Policy(1, Duration.ofMillis(5), 64, Duration.ofMillis(10))));
        private final KisRestTransport budget = new KisRestTransport(queue, "local");

        Stub() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    var headers = exchange.getRequestHeaders();
                    requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI()
                            + " " + headers.getFirst("tr_id") + " " + headers.getFirst("tr_cont")
                            + " " + headers.getFirst("authorization")
                            + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    var reply = replies.poll();
                    if (reply == null) reply = new Reply(500, () -> "{}", "");
                    if (!reply.continuation.isEmpty()) {
                        exchange.getResponseHeaders().set("tr_cont", reply.continuation);
                    }
                    byte[] body = reply.body.get().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(reply.status, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }

        public void reply(String body) { reply(200, body, ""); }
        public void reply(int status, String body, String continuation) {
            replies.add(new Reply(status, () -> body, continuation));
        }
        public void reply(Supplier<String> body) { reply(body, ""); }
        public void reply(Supplier<String> body, String continuation) {
            replies.add(new Reply(200, body, continuation));
        }
        public KisOrderChannels channels(com.stock.api.auth.KisAccountResolver resolver, KisVault vault,
                                         KisTokenProvider tokens, ObjectMapper json, java.time.Clock clock) {
            return channels(resolver, vault, tokens, json, clock, budget);
        }

        public KisServerQuotes quotes(ObjectMapper json, KisRestTransport rest) {
            return new KisServerQuotes(new KisGateway(json, localPort(), rest), true, "market-key", "market-secret");
        }

        public KisAuthenticatedClient reads(com.stock.api.auth.KisAccountResolver resolver, KisVault vault,
                                            KisTokenProvider tokens, ObjectMapper json, KisRestTransport rest,
                                            KisServerQuotes quotes) {
            return new DefaultKisAuthenticatedClient(resolver, vault, tokens,
                    new KisGateway(json, localPort(), rest), quotes);
        }

        public KisOrderChannels channels(com.stock.api.auth.KisAccountResolver resolver, KisVault vault,
                                         KisTokenProvider tokens, ObjectMapper json, java.time.Clock clock,
                                         KisRestTransport rest) {
            return new KisOrderChannels(resolver, vault, tokens, json, clock, java.util.Set.of("REFUSED"),
                    rest, localPort());
        }

        private int localPort() {
            int port = server.getAddress().getPort();
            if (port <= 0 || !server.getAddress().getAddress().isLoopbackAddress())
                throw new IllegalStateException("Local mock required");
            return port;
        }

        public void reset() { requests.clear(); replies.clear(); }
        @Override public void close() { server.stop(0); queue.close(); }
    }

    public static void prepareQuotes(KisServerQuotes quotes, Stub kis) {
        kis.reset();
        kis.reply(TOKEN.replace("sample-token", "market-token"));
        var token = quotes.token();
        if (kis.requests.isEmpty()) {
            quotes.reject(token);
            quotes.token();
        }
        org.junit.jupiter.api.Assertions.assertTrue(kis.requests.getFirst().contains("market-key"));
        kis.reset();
    }

    @Bean Stub stub() throws IOException { return new Stub(); }

    @Bean @Primary
    KisGateway localGateway(ObjectMapper json, Stub stub) {
        return new KisGateway(json, stub.server.getAddress().getPort(), stub.budget);
    }

    static String key(int n) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) n);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Bean @Primary
    KisVault testVault(ObjectMapper json) throws IOException {
        var file = Files.createTempFile("kis-test-", ".properties");
        try {
            Files.writeString(file, "activeVersion=1\naes.1=" + key(1) + "\nfingerprint=" + key(2));
            return new KisVault(json, file.toString());
        } finally {
            Files.delete(file);
        }
    }
}
