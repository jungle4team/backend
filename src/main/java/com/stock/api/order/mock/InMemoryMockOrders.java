package com.stock.api.order.mock;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.recovery.MarketRecovery.Connection;
import com.stock.api.market.recovery.MarketRecovery.Freshness;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.MarketSubscriptions.Lease;
import com.stock.api.order.port.OrderGateway;
import com.stock.api.order.port.VirtualBalanceReader;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Deterministic local stand-in for the mock server. No Spring registration, persistence or network.
 * The caller binds the virtual account to its own authorized quote lease on the server.
 */
public final class InMemoryMockOrders implements OrderGateway, VirtualBalanceReader {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private final Clock clock;
    private final Duration maxAge;
    private final MockBalances balances = new MockBalances();
    private final Map<Key, Receipt> orders = new HashMap<>();
    private record Stream(VirtualAccount account, MarketKey market) {}
    private record BookTime(Instant quotedAt, Instant receivedAt) {}
    private final Map<Stream, BookTime> latest = new HashMap<>();

    public InMemoryMockOrders(Clock clock, Duration maxAge) {
        this.clock = Objects.requireNonNull(clock);
        if (!maxAge.isPositive()) throw new IllegalArgumentException("Invalid quote lifetime");
        this.maxAge = maxAge;
    }

    /** Server-provided demo fixtures only. One fresh account per scenario. */
    public synchronized void seed(Balance initial) { balances.seed(initial); }

    @Override public synchronized Balance balance(VirtualAccount account) { return balances.get(account); }

    private static void requireVirtual(Key key) {
        if (!(key.account() instanceof VirtualAccount))
            throw new IllegalArgumentException("This adapter only accepts virtual accounts");
    }

    @Override public synchronized Receipt submit(LimitOrder order) {
        requireVirtual(order.key());
        var existing = orders.get(order.key());
        if (existing != null) {
            if (!existing.order().equals(order)) throw new IllegalArgumentException("clientOrderId conflict");
            return existing;
        }
        Instant now = clock.instant();
        if (!order.tradingDay().equals(LocalDate.ofInstant(now, KST)))
            throw new IllegalArgumentException("Expected today's KRX order");
        var reason = balances.reserve(order);
        var receipt = new Receipt(order, now, reason.isPresent() ? State.REJECTED : State.OPEN, List.of(), reason);
        orders.put(order.key(), receipt);
        return receipt;
    }

    @Override public synchronized Optional<Receipt> find(Key key) {
        requireVirtual(key);
        return Optional.ofNullable(orders.get(key));
    }

    @Override public synchronized Receipt cancel(Key key) {
        var existing = find(key).orElseThrow();
        if (existing.state() == State.CANCELED) return existing;
        if (existing.remainingQuantity() == 0) throw new IllegalStateException("Order is closed");
        var canceled = new Receipt(existing.order(), existing.receivedAt(), State.CANCELED,
                existing.executions(), Optional.empty());
        balances.release(existing);
        orders.put(key, canceled);
        return canceled;
    }

    /** Feed KRX books in arrival order. Simulate full fills at the best opposing price, without depth. */
    public List<Receipt> onBook(VirtualAccount virtualAccount, Lease lease, MarketEvent.Book event) {
        // A provider may publish synchronously. Never wait for its lease while holding the order lock.
        if (!lease.key().equals(event.key()) || !lease.isCurrent(event.generation())
                || !lease.canEvaluate(event.generation())) return List.of();
        return match(virtualAccount, event);
    }

    private synchronized List<Receipt> match(VirtualAccount virtualAccount, MarketEvent.Book event) {
        var market = event.key().market();
        var status = event.status();
        var book = event.book();
        if (market.venue() != MarketKey.Venue.KRX || !status.canEvaluate()
                || status.connection() != Connection.CONNECTED || status.freshness() != Freshness.FRESH
                || status.phase() != MarketPhase.REGULAR || book.phase() != MarketPhase.REGULAR)
            return List.of();

        Instant now = clock.instant();
        Instant quotedAt = market.tradingDay().atTime(book.time()).atZone(KST).toInstant();
        if (!market.tradingDay().equals(LocalDate.ofInstant(now, KST))
                || quotedAt.isAfter(event.receivedAt()) || event.receivedAt().isAfter(now)
                || Duration.between(quotedAt, now).compareTo(maxAge) >= 0) return List.of();

        // Multiple updates may share both timestamps and cumulative volume. Only OPEN orders can fill.
        var stream = new Stream(Objects.requireNonNull(virtualAccount), market);
        var previous = latest.get(stream);
        if (previous != null && (quotedAt.isBefore(previous.quotedAt())
                || event.receivedAt().isBefore(previous.receivedAt()))) return List.of();
        latest.put(stream, new BookTime(quotedAt, event.receivedAt()));
        var ask = book.asks().getFirst();
        var bid = book.bids().getFirst();
        if (!book.hasBothSides() || bid.price() >= ask.price()
                || ask.quantity() <= 0 || bid.quantity() <= 0) return List.of();

        var fills = new ArrayList<Receipt>();
        for (var entry : orders.entrySet()) {
            var current = entry.getValue();
            var order = current.order();
            if (current.state() != State.OPEN || !entry.getKey().account().equals(virtualAccount)
                    || !order.symbol().equals(book.symbol()) || !order.tradingDay().equals(market.tradingDay())
                    || !quotedAt.isAfter(current.receivedAt())) continue;
            boolean buy = order.side() == Side.BUY;
            long price = buy ? ask.price() : bid.price();
            if (buy ? price > order.limitPrice() : price < order.limitPrice()) continue;
            var fill = new Fill(price, order.quantity(), quotedAt);
            // One execution per order in the full-fill simulator. IDs are scoped by order key.
            var result = new Receipt(order, current.receivedAt(), State.FILLED,
                    List.of(new Execution("1", fill)), Optional.empty());
            balances.settle(order, fill);
            entry.setValue(result);
            fills.add(result);
        }
        return List.copyOf(fills);
    }
}
