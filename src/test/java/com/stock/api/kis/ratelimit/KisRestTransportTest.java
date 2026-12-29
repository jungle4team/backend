package com.stock.api.kis.ratelimit;

import com.stock.api.kis.ratelimit.KisRestExecutor.Policy;
import com.stock.api.kis.ratelimit.KisRestExecutor.RateLimited;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.kis.ratelimit.KisRestExecutor.Priority.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
@SuppressWarnings("unchecked")
class KisRestTransportTest {
    private static final Duration WINDOW = Duration.ofSeconds(1);
    private static final Duration WAIT = Duration.ofSeconds(10);
    private final AtomicLong now = new AtomicLong();
    private final KisRestExecutor executor = new KisRestExecutor(Map.of("test",
            new Policy(1, WINDOW, 8, WINDOW.multipliedBy(3))), now::get);
    private final KisRestTransport transport = new KisRestTransport(executor, "test");
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = mock(HttpClient.class);
    private final HttpRequest query = HttpRequest.newBuilder(URI.create("https://example.invalid/quote")).build();
    private final HttpRequest order = HttpRequest.newBuilder(URI.create("https://example.invalid/order"))
            .POST(HttpRequest.BodyPublishers.ofString("{}")).build();

    KisRestTransportTest() {
        when(http.followRedirects()).thenReturn(HttpClient.Redirect.NEVER);
    }

    @AfterEach void close() { executor.close(); }

    @Test void sharedRateOnlyChangesWithAnExplicitPositiveSetting() {
        assertEquals(new Policy(1, WINDOW, 32, Duration.ofSeconds(3)), KisRestTransport.sharedPolicy(null));
        assertEquals(3, KisRestTransport.sharedPolicy("3").calls());
        for (var value : new String[]{"", "0", "-1", "1.5", "invalid", "2147483648"})
            assertThrows(IllegalArgumentException.class, () -> KisRestTransport.sharedPolicy(value));
    }

    private void advance() {
        now.addAndGet(WINDOW.toNanos());
        executor.clockAdvanced();
    }

    private void respond(int status, String text) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(text);
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
    }

    @Test void orderOvertakesQueuedQuoteAndPreservesBusinessRejection() throws Exception {
        respond(200, "{\"rt_cd\":\"1\",\"msg_cd\":\"REJECTED\"}");
        transport.send(http, json, query, QUERY, WAIT).result().toCompletableFuture().get();
        var waiting = transport.send(http, json, query, QUERY, WAIT);
        var urgent = transport.send(http, json, order, ORDER, WAIT);
        advance();
        var response = urgent.result().toCompletableFuture().get();
        assertEquals(200, response.status());
        assertEquals("1", response.body().path("rt_cd").asString());
        verify(http, times(1)).sendAsync(eq(query), any());
        advance();
        waiting.result().toCompletableFuture().get();
        var sequence = inOrder(http);
        sequence.verify(http).sendAsync(eq(query), any());
        sequence.verify(http).sendAsync(eq(order), any());
        sequence.verify(http).sendAsync(eq(query), any());
    }

    @Test void permitHoldsBudgetUntilDispatchOrRelease() {
        respond(200, "{}");
        var permit = transport.reserveOrder(WAIT, WINDOW.multipliedBy(3));
        var quote = transport.send(http, json, query, QUERY, WAIT);
        advance();
        assertFalse(quote.result().toCompletableFuture().isDone());
        permit.send(http, json, order);
        assertThrows(RejectedExecutionException.class, () -> permit.send(http, json, order));
        assertFalse(quote.result().toCompletableFuture().isDone());
        advance();
        quote.result().toCompletableFuture().join();
        verify(http, times(1)).sendAsync(eq(order), any());
    }

    @Test void expiredOrClosedPermitsCannotSend() {
        respond(200, "{}");
        var permit = transport.reserveOrder(WAIT, WINDOW);
        advance();
        var next = transport.reserveOrder(WAIT, WINDOW);
        assertThrows(KisRestExecutor.PermitUnavailable.class, () -> permit.send(http, json, order));
        next.close();
        assertThrows(RejectedExecutionException.class, () -> next.send(http, json, order));
        transport.send(http, json, query, QUERY, WAIT).result().toCompletableFuture().join();
        verify(http, never()).sendAsync(eq(order), any());
    }

    @Test void cooldownFromConcurrentQueryRefusesReservedOrderBeforeHttp() {
        try (var shared = new KisRestExecutor(Map.of("shared", new Policy(2, WINDOW, 8, WINDOW)), now::get)) {
            var rest = new KisRestTransport(shared, "shared");
            try (var permit = rest.reserveOrder(WAIT, WAIT)) {
                respond(429, "{}");
                assertInstanceOf(RateLimited.class, failure(rest.send(http, json, query, QUERY, WAIT)));
                assertThrows(KisRestExecutor.PermitUnavailable.class, () -> permit.send(http, json, order));
                verify(http, never()).sendAsync(eq(order), any());
            }
        }
    }

    @Test void http429NeedsNoJsonAndNeverResendsOrder() {
        respond(429, "not JSON");
        checkCooldown();
    }

    @Test void detectsBrokerLimitEvenOnServerError() {
        respond(500, "{\"rt_cd\":\"1\",\"msg_cd\":\"EGW00201\"}");
        checkCooldown();
    }

    @Test void ledgerThroughputLimitAlsoCoolsDownWithoutResubmitting() {
        respond(200, "{\"rt_cd\":\"1\",\"msg_cd\":\"EGW00215\"}");
        checkCooldown();
    }

    private void checkCooldown() {
        var failed = transport.send(http, json, order, ORDER, WAIT);
        assertInstanceOf(RateLimited.class, failure(failed));
        advance();
        var quote = transport.send(http, json, query, QUERY, WINDOW);
        advance();
        assertInstanceOf(KisRestExecutor.QueueTimeout.class, failure(quote));
        advance();
        respond(200, "{\"rt_cd\":\"0\"}");
        transport.send(http, json, query, QUERY, WAIT).result().toCompletableFuture().join();
        verify(http, times(1)).sendAsync(eq(order), any());
        verify(http, times(1)).sendAsync(eq(query), any());
    }

    @Test void preservesUnknownOrderWithoutReplay() {
        var unknown = new HttpTimeoutException("unknown");
        when(http.sendAsync(eq(order), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(unknown));
        assertSame(unknown, failure(transport.send(http, json, order, ORDER, WAIT)));
        advance();
        respond(200, "{}");
        transport.send(http, json, query, QUERY, WAIT).result().toCompletableFuture().join();
        verify(http, times(1)).sendAsync(eq(order), any());
    }

    @Test void rejectsRedirectingOrderClientBeforeSubmission() {
        when(http.followRedirects()).thenReturn(HttpClient.Redirect.ALWAYS);
        assertThrows(IllegalArgumentException.class, () -> transport.send(http, json, order, ORDER, WAIT));
        verify(http, never()).sendAsync(any(), any());
    }

    private static Throwable failure(KisRestExecutor.Ticket<?> ticket) {
        return assertThrows(CompletionException.class, () -> ticket.result().toCompletableFuture().join()).getCause();
    }
}
