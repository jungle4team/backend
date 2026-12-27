package com.stock.api.order.application;

import com.stock.api.order.port.OrderGateway.*;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/** An edit always creates a new immutable draft. Expiry uses wall time, even during playback. */
public record OrderDraft(UUID id, long userId, LimitOrder order, Instant expiresAt) {
    public static final Duration LIFETIME = Duration.ofMinutes(5);

    public record Terms(UUID clientOrderId, String symbol, Side side, long limitPrice, long quantity) {
        public LimitOrder forAccount(VirtualAccount account, LocalDate day) {
            return new LimitOrder(new Key(account, clientOrderId), symbol, day, side, limitPrice, quantity);
        }
    }

    public OrderDraft {
        Objects.requireNonNull(id);
        Objects.requireNonNull(expiresAt);
        if (userId <= 0 || !(order.key().account() instanceof VirtualAccount))
            throw new IllegalArgumentException("Missing owner or virtual account");
        Math.multiplyExact(order.limitPrice(), order.quantity());
    }

    public static OrderDraft create(long owner, VirtualAccount account, Terms terms, LocalDate tradingDay, Instant now) {
        return new OrderDraft(UUID.randomUUID(), owner, terms.forAccount(account, tradingDay), now.plus(LIFETIME));
    }

    public void checkOwner(long owner, VirtualAccount account) {
        if (userId != owner || !order.key().account().equals(account)) throw new SecurityException("Wrong owner");
    }

    public LimitOrder confirm(long owner, VirtualAccount account, Terms reviewed, boolean confirmed,
                              LocalDate tradingDay, Instant now) {
        checkOwner(owner, account);
        if (!confirmed || !now.isBefore(expiresAt) || !order.equals(reviewed.forAccount(account, tradingDay)))
            throw new IllegalStateException("Review a fresh order draft");
        return order;
    }
}
