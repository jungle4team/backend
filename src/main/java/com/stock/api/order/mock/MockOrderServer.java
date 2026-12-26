package com.stock.api.order.mock;

import com.stock.api.order.port.OrderGateway.VirtualAccount;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.NoSuchElementException;
import static com.stock.api.order.mock.MockWire.*;

/** One isolated loopback server per demo. Only server-side setup can seed an account. */
public final class MockOrderServer implements AutoCloseable {
    private final HttpServer http;
    private final byte[] expected;
    private final InMemoryMockOrders orders;

    public MockOrderServer(int port, String token, Clock clock, Balance initial) throws IOException {
        expected = auth(token).getBytes(StandardCharsets.UTF_8);
        orders = new InMemoryMockOrders(clock, Duration.ofSeconds(5));
        orders.seed(initial);
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 16);
        http.createContext("/", this::handle);
        http.start();
    }

    public int port() { return http.getAddress().getPort(); }
    @Override public void close() { http.stop(0); }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String supplied = exchange.getRequestHeaders().getFirst("Authorization");
            if (supplied == null || !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            if (!exchange.getRequestMethod().equals("POST")) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_BYTES + 1);
            if (body.length > MAX_BYTES) {
                exchange.sendResponseHeaders(413, -1);
                return;
            }
            byte[] response;
            try {
                response = JSON.writeValueAsBytes(dispatch(exchange.getRequestURI().getPath(), body));
            } catch (NoSuchElementException e) {
                exchange.sendResponseHeaders(404, -1);
                return;
            } catch (IllegalArgumentException e) {
                exchange.sendResponseHeaders(400, -1);
                return;
            } catch (IllegalStateException e) {
                exchange.sendResponseHeaders(409, -1);
                return;
            } catch (RuntimeException e) {
                exchange.sendResponseHeaders(500, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private Object dispatch(String path, byte[] body) {
        return switch (path) {
            case "/submit" -> Result.of(orders.submit(JSON.readValue(body, Order.class).order()));
            case "/find" -> Result.of(orders.find(JSON.readValue(body, Id.class).key()).orElseThrow());
            case "/cancel" -> Result.of(orders.cancel(JSON.readValue(body, Id.class).key()));
            case "/balance" -> orders.balance(JSON.readValue(body, VirtualAccount.class));
            default -> throw new NoSuchElementException();
        };
    }
}
