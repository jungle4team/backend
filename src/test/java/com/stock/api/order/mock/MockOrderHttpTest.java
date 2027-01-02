package com.stock.api.order.mock;

import com.stock.api.order.port.OrderGateway.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class MockOrderHttpTest extends VirtualOrderGatewayContract {
    private final String token = UUID.randomUUID().toString();
    private MockOrderServer server;
    private MockOrderClient client;

    @Override protected Fixture connect(Balance initial) {
        try {
            server = new MockOrderServer(0, token, Clock.fixed(OPEN, KST), initial);
            client = new MockOrderClient(server.port(), token);
            return new Fixture(client, client);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    @AfterEach void stop() {
        if (client != null) client.close();
        if (server != null) server.close();
    }

    @Test void malformedSuccessCannotBeTreatedAsAnInvalidDraftOrRetriedMutation() throws Exception {
        var endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
        endpoint.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write(new byte[]{'{', '}'});
            }
        });
        endpoint.start();
        try (var malformed = new MockOrderClient(endpoint.getAddress().getPort(), token)) {
            var key = new Key(account, UUID.randomUUID());
            var order = new LimitOrder(key, "005930", DAY, Side.BUY, 100, 1);
            assertThrows(OutcomeUnknown.class, () -> malformed.submit(order));
            assertThrows(OutcomeUnknown.class, () -> malformed.find(key));
            assertThrows(OutcomeUnknown.class, () -> malformed.cancel(key));
        } finally {
            endpoint.stop(0);
        }
    }

    @Test void wrongTokenDeniedAndOfflineSubmitHasUnknownOutcome() {
        connect(new Balance(account, 1000, 0, Map.of()));
        try (var denied = new MockOrderClient(server.port(), UUID.randomUUID().toString())) {
            assertThrows(SecurityException.class, () -> denied.balance(account));
        }
        server.close();
        server = null;
        var key = new Key(account, UUID.randomUUID());
        assertThrows(OutcomeUnknown.class, () ->
                client.submit(new LimitOrder(key, "005930", DAY, Side.BUY, 100, 1)));
    }
}
