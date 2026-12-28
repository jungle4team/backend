package com.stock.api.order.application;

import com.stock.api.market.model.StockSymbol;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/** An edit always creates a new immutable draft. Expiry uses wall time, even during playback. */
public record OrderDraft(UUID id, long userId, LimitOrder order, Instant expiresAt,
                         BigDecimal projectedWeightPercent) {
    public OrderDraft(UUID id, long userId, LimitOrder order, Instant expiresAt) {
        this(id, userId, order, expiresAt, null);
    }

    public static final Duration LIFETIME = Duration.ofMinutes(5);

    public record Terms(UUID clientOrderId, String symbol, Side side, long limitPrice, long quantity) {
        public static Terms validate(Terms terms) {
            if (terms == null || terms.clientOrderId() == null || terms.symbol() == null || terms.side() == null
                    || !StockSymbol.valid(terms.symbol()) || terms.limitPrice() <= 0 || terms.quantity() <= 0
                    || terms.quantity() > Long.MAX_VALUE / terms.limitPrice())
                throw new IllegalArgumentException("Invalid terms");
            return terms;
        }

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

    public long expectedAmount() { return Math.multiplyExact(order.limitPrice(), order.quantity()); }

    /** Mark the single holding at the limit, including reserved assets. No fees or assumed prices for other holdings. */
    OrderDraft preview(Balance balance) {
        if (!balance.account().equals(order.key().account())) throw new SecurityException("Wrong balance");
        if (balance.positions().entrySet().stream().anyMatch(e ->
                !e.getKey().equals(order.symbol()) && e.getValue().quantity() > 0)) return this;
        var position = balance.position(order.symbol());
        // Reservations still count towards total wealth but cannot fund another order.
        if (order.side() == Side.BUY ? expectedAmount() > balance.availableCash()
                : order.quantity() > position.sellableQuantity()) return this;
        var holding = BigDecimal.valueOf(position.quantity())
                .multiply(BigDecimal.valueOf(order.limitPrice()));
        var assets = holding.add(BigDecimal.valueOf(balance.cash()));
        var amount = BigDecimal.valueOf(expectedAmount());
        var projected = order.side() == Side.BUY ? holding.add(amount) : holding.subtract(amount);
        var weight = projected.movePointRight(2).divide(assets, 2, RoundingMode.HALF_UP);
        return new OrderDraft(id, userId, order, expiresAt, weight);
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
