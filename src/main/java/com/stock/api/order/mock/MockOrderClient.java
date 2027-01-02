package com.stock.api.order.mock;

import com.stock.api.order.port.OrderGateway;
import com.stock.api.order.port.VirtualBalanceReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.NoSuchElementException;
import java.util.Optional;
import static com.stock.api.order.mock.MockWire.*;

/** Internal adapter. Never retry mutations on an ambiguous transport outcome. */
public final class MockOrderClient implements OrderGateway, VirtualBalanceReader, AutoCloseable {
    private final URI origin;
    private final String authorization;
    private final HttpClient http;

    public MockOrderClient(int port, String token) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid port");
        origin = URI.create("http://127.0.0.1:" + port);
        authorization = auth(token);
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(2)).build();
    }

    @Override public void close() { http.shutdownNow(); }

    @Override public Receipt submit(LimitOrder order) {
        var result = receipt(call("/submit", Order.of(order), Result.class));
        if (!result.order().equals(order)) throw new OutcomeUnknown(new IllegalStateException("Wrong order"));
        return result;
    }

    @Override public Optional<Receipt> find(Key key) {
        try { return Optional.of(byKey("/find", key)); }
        catch (NoSuchElementException missing) { return Optional.empty(); }
    }

    @Override public Receipt cancel(Key key) { return byKey("/cancel", key); }

    private Receipt receipt(Result result) {
        try {
            return result.receipt();
        } catch (IllegalArgumentException | NullPointerException malformed) {
            // A 200 response without a valid receipt does not prove that a mutation was rejected.
            throw new OutcomeUnknown(malformed);
        }
    }

    private Receipt byKey(String path, Key key) {
        var result = receipt(call(path, Id.of(key), Result.class));
        if (!result.order().key().equals(key)) throw new OutcomeUnknown(new IllegalStateException("Wrong key"));
        return result;
    }

    @Override public Balance balance(VirtualAccount account) {
        var balance = call("/balance", account, Balance.class);
        if (!balance.account().equals(account)) throw new IllegalStateException("Wrong account");
        return balance;
    }

    private <T> T call(String path, Object input, Class<T> type) {
        var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(3))
                .header("Authorization", authorization).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(input))).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return switch (response.statusCode()) {
                case 200 -> JSON.readValue(response.body(), type);
                case 400 -> throw new IllegalArgumentException("Invalid request or conflicting order");
                case 401 -> throw new SecurityException("Mock authorization failed");
                case 404 -> throw new NoSuchElementException();
                case 409 -> throw new IllegalStateException("Order is closed");
                default -> throw new OutcomeUnknown(new IOException("Mock status " + response.statusCode()));
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OutcomeUnknown(e);
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw new OutcomeUnknown(e);
        }
    }
}
