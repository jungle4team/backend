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
    public record Response(int status, JsonNode body) {}

    // Legacy callers have no configured alias. Share one conservative process-wide budget.
    private static final class Default {
        private static final String ALIAS = "shared-rest";
        private static final KisRestTransport INSTANCE = new KisRestTransport(
                new KisRestExecutor(Map.of(ALIAS, new KisRestExecutor.Policy(
                        1, Duration.ofSeconds(1), 32, Duration.ofSeconds(3)))), ALIAS);
    }

    public static KisRestTransport shared() { return Default.INSTANCE; }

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

    private static Response decode(ObjectMapper json, HttpResponse<String> response) {
        int status = response.statusCode();
        RateLimited.check(status, null);
        JsonNode body;
        try {
            body = json.readTree(response.body());
        } catch (RuntimeException malformed) {
            // Do not expose raw broker payloads in parsing exceptions.
            throw new IllegalStateException("Unreadable KIS response (HTTP " + status + ")");
        }
        if (body == null || !body.isObject()) {
            throw new IllegalStateException("Invalid KIS response (HTTP " + status + ")");
        }
        RateLimited.check(status, body.path("msg_cd").asString(""));
        return new Response(status, body);
    }
}
