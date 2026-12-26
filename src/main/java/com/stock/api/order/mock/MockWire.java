package com.stock.api.order.mock;

import com.stock.api.order.port.OrderGateway.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;

/** Only virtual account UUIDs are representable on this protocol. */
final class MockWire {
    static final ObjectMapper JSON = new ObjectMapper();
    static final int MAX_BYTES = 64 * 1024;

    record Id(VirtualAccount account, UUID clientOrderId) {
        static Id of(Key key) {
            if (!(key.account() instanceof VirtualAccount account)) throw new IllegalArgumentException("Virtual only");
            return new Id(account, key.clientOrderId());
        }

        Key key() { return new Key(account, clientOrderId); }
    }

    record Order(Id id, String symbol, LocalDate day, Side side, long price, long quantity) {
        static Order of(LimitOrder o) {
            return new Order(Id.of(o.key()), o.symbol(), o.tradingDay(), o.side(), o.limitPrice(), o.quantity());
        }

        LimitOrder order() { return new LimitOrder(id.key(), symbol, day, side, price, quantity); }
    }

    record Result(Order order, Instant receivedAt, State state, List<Execution> executions, Rejection reason) {
        static Result of(Receipt r) {
            return new Result(Order.of(r.order()), r.receivedAt(), r.state(), r.executions(), r.rejection().orElse(null));
        }

        Receipt receipt() { return new Receipt(order.order(), receivedAt, state, executions, Optional.ofNullable(reason)); }
    }

    static String auth(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{32,128}"))
            throw new IllegalArgumentException("Expected a dedicated demo token");
        return "Bearer " + token;
    }
}
