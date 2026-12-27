package com.stock.api.order.mock;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.stream.*;
import com.stock.api.market.stream.MarketSubscriptions.Lease;
import com.stock.api.order.port.OrderGateway.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Each open order owns leases independent of browser tabs. Provider shares the actual upstream. */
final class MockOrderFeed implements AutoCloseable {
    private record Watch(Lease trades, Lease books) implements AutoCloseable {
        public void close() {
            try { books.close(); } finally { trades.close(); }
        }
    }

    private final InMemoryMockOrders engine;
    private final MarketDataProvider provider;
    private final long scope;
    private final VirtualAccount account;
    private final Map<Key, Watch> watches = new ConcurrentHashMap<>();
    private boolean closed;

    MockOrderFeed(InMemoryMockOrders engine, MarketDataProvider provider, long scope, VirtualAccount account) {
        if (scope < 1) throw new IllegalArgumentException("Invalid scope");
        this.engine = engine;
        this.provider = Objects.requireNonNull(provider);
        this.scope = scope;
        this.account = account;
    }

    synchronized Receipt submit(LimitOrder order) {
        if (closed || !account.equals(order.key().account())) throw new IllegalArgumentException("Inactive account");
        if (engine.find(order.key()).isPresent()) return engine.submit(order);
        var market = new MarketKey(order.symbol(), MarketKey.Venue.KRX, order.tradingDay());
        var trades = provider.acquire(new SubscriptionKey(scope, market, Channel.TRADE, provider.source()));
        try {
            var books = provider.acquire(new SubscriptionKey(scope, market, Channel.BOOK, provider.source()));
            watches.put(order.key(), new Watch(trades, books));
        } catch (RuntimeException error) {
            trades.close();
            throw error;
        }
        try {
            var receipt = engine.submit(order);
            if (receipt.remainingQuantity() == 0) release(order.key());
            return receipt;
        } catch (RuntimeException error) {
            release(order.key());
            throw error;
        }
    }

    synchronized Receipt cancel(Key key) {
        var receipt = engine.cancel(key);
        release(key);
        return receipt;
    }

    private void release(Key key) {
        var watch = watches.remove(key);
        if (watch != null) watch.close();
    }

    // Feed callbacks can own the provider lock. Never acquire the submission monitor here.
    List<Receipt> onBook(MarketEvent.Book event) {
        for (var watch : watches.values()) {
            if (!watch.books.key().equals(event.key()) || !watch.books.isCurrent(event.generation())) continue;
            var filled = engine.onBook(account, watch.books, event);
            for (var receipt : filled) {
                if (receipt.remainingQuantity() == 0) release(receipt.order().key());
            }
            return filled;
        }
        return List.of();
    }

    @Override public synchronized void close() {
        closed = true;
        List.copyOf(watches.keySet()).forEach(this::release);
    }
}
