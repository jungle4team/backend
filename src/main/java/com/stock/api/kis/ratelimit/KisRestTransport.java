package com.stock.api.kis.ratelimit;

import com.stock.api.kis.ratelimit.KisRestExecutor.Priority;
import com.stock.api.kis.ratelimit.KisRestExecutor.RateLimited;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** One HTTP exchange per ticket. The caller owns the client and endpoint-specific acceptance rules. */
public final class KisRestTransport {
    public record Response(int status, JsonNode body, String continuation) {
        public Response(int status, JsonNode body) { this(status, body, ""); }
        @Override public String toString() { return "Response[redacted]"; }
    }

    public final class OrderPermit implements AutoCloseable {
        private final KisRestExecutor.OrderPermit slot;
        private OrderPermit(KisRestExecutor.OrderPermit slot) { this.slot = slot; }

        public Response send(HttpClient http, ObjectMapper json, HttpRequest request) {
            if (http.followRedirects() != HttpClient.Redirect.NEVER || !"POST".equals(request.method()))
                throw new IllegalArgumentException("Invalid order transport");
            return slot.dispatch(() -> http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .thenApply(response -> decode(json, response))).toCompletableFuture().join();
        }

        @Override public void close() { slot.close(); }
    }

    public OrderPermit reserveOrder(Duration wait, Duration lifetime) {
        return new OrderPermit(executor.reserve(alias, wait, lifetime));
    }

    // Read once per process. Never increase the budget just because live orders were enabled.
    private static final class Default {
        private static final String ALIAS = "shared-rest";
        private static final KisRestTransport INSTANCE = new KisRestTransport(
                new KisRestExecutor(Map.of(ALIAS, sharedPolicy(System.getenv("KIS_REST_CALLS_PER_SECOND")))), ALIAS);
    }

    static KisRestExecutor.Policy sharedPolicy(String configured) {
        int calls = 1;
        if (configured != null) {
            try {
                calls = Integer.parseInt(configured);
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("KIS_REST_CALLS_PER_SECOND must be a positive integer");
            }
            if (calls <= 0) throw new IllegalArgumentException("KIS_REST_CALLS_PER_SECOND must be a positive integer");
        }
        return new KisRestExecutor.Policy(calls, Duration.ofSeconds(1), 32, Duration.ofSeconds(3));
    }

    public static KisRestTransport shared() { return Default.INSTANCE; }

    public KisRestExecutor.Policy policy() { return executor.policy(alias); }

    private final KisRestExecutor executor;
    private final String alias;

    public KisRestTransport(KisRestExecutor executor, String alias) {
        this.executor = Objects.requireNonNull(executor);
        this.alias = Objects.requireNonNull(alias);
    }

    public KisRestExecutor.Ticket<Response> send(HttpClient http, ObjectMapper json, HttpRequest request,
            Priority priority, Duration maxWait) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(json);
        Objects.requireNonNull(http);
        if (priority == Priority.ORDER && http.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException("Order redirects must be disabled");
        }
        return executor.submit(alias, priority, maxWait, () ->
                http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                        .thenApply(response -> decode(json, response)));
    }

    /** Account endpoints retain their existing token and error handling while sharing the same queue. */
    public <T> KisRestExecutor.Ticket<T> read(HttpClient client, HttpRequest request, Priority priority,
                                              java.util.function.Function<HttpResponse<byte[]>, T> decode) {
        if (!"GET".equals(request.method()) || client.followRedirects() != HttpClient.Redirect.NEVER)
            throw new IllegalArgumentException("Expected a read without redirects");
        return executor.submit(alias, priority, Duration.ofSeconds(6), () ->
                client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).thenApply(decode));
    }

    public static final class InvalidPayload extends IllegalStateException {
        private final int status;
        private InvalidPayload(int status) {
            super("Invalid KIS response (HTTP " + status + ")");
            this.status = status;
        }
        public int status() { return status; }
    }

    private static Response decode(ObjectMapper json, HttpResponse<String> response) {
        int status = response.statusCode();
        RateLimited.check(status, null);
        JsonNode body;
        try {
            body = json.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.body());
        } catch (RuntimeException malformed) {
            // Do not expose raw broker payloads in parsing exceptions.
            throw new InvalidPayload(status);
        }
        if (body == null || !body.isObject()) {
            throw new InvalidPayload(status);
        }
        RateLimited.check(status, body.path("msg_cd").asString(""));
        var headers = response.headers();
        String continuation = headers == null ? "" : headers.firstValue("tr_cont").orElse("").strip();
        return new Response(status, body, continuation);
    }
}
