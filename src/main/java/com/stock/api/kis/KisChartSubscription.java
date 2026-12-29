package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.stream.LatestTickSource;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.market.stream.MarketSubscriptions.Lease;
import com.stock.api.market.stream.SubscriptionKey;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.Optional;

/** One chart tab. All state changes use the same lock as the provider's socket callbacks. */
public final class KisChartSubscription implements AutoCloseable, LatestTickSource {
    public enum BookState { WAITING, READY, STALE, NO_CAPACITY, REJECTED, TIMED_OUT }
    public record View(Venue selected, BookState state, Optional<MarketEvent.Book> book) {}

    private final MarketDataProvider feed;
    private final KisChartRegistry registry;
    private final String symbol;
    private final LocalDate day;
    private final EnumMap<Venue, Lease> trades = new EnumMap<>(Venue.class);
    private Lease active, candidate;
    private Venue selected;
    private BookState state;
    private long selectedAt;
    private boolean closed;

    KisChartSubscription(KisChartRegistry registry, MarketKey initial) {
        this.registry = registry;
        this.feed = registry.feed;
        symbol = initial.symbol();
        day = initial.tradingDay();
        try {
            for (var venue : Venue.values()) trades.put(venue, feed.acquire(key(venue, Channel.TRADE)));
            select(initial.venue());
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    private SubscriptionKey key(Venue venue, Channel channel) {
        return new SubscriptionKey(registry.scope, new MarketKey(symbol, venue, day), channel, feed.source());
    }

    /** Changing the visible venue never releases a trade lease. Re-select to retry a failed book. */
    public View select(Venue venue) {
        synchronized (feed) {
            requireOpen();
            var target = key(venue, Channel.BOOK);
            if (candidate != null && candidate.key().equals(target)) return view();
            discardCandidate();
            selected = venue;
            if (active != null && active.key().equals(target)) {
                state = BookState.READY;
            } else {
                try {
                    candidate = feed.acquire(target);
                    registry.awaitBook(target, this);
                    state = BookState.WAITING;
                    selectedAt = registry.now();
                    promoteIfReady();
                } catch (KisMarketProvider.CapacityExceeded limit) {
                    state = BookState.NO_CAPACITY;
                }
            }
            return view();
        }
    }

    /** The previous venue remains subscribed while waiting but is never exposed as the new book. */
    public View view() {
        synchronized (feed) {
            requireOpen();
            if (state != BookState.READY) return new View(selected, state, Optional.empty());
            var book = registry.latestBook(active);
            return new View(selected, book.isPresent() ? BookState.READY : BookState.STALE, book);
        }
    }

    @Override public Optional<MarketEvent.Trade> latestTick(MarketKey market) {
        synchronized (feed) {
            if (closed || !day.equals(LocalDate.now(feed.clock().withZone(MarketDataProvider.KST)))) return Optional.empty();
            var lease = trades.get(market.venue());
            if (lease == null || !lease.key().market().equals(market)) return Optional.empty();
            return registry.latestTick(lease);
        }
    }

    boolean holdsSelectedBook(MarketKey market) {
        synchronized (feed) {
            // Selection survives a failed switch. Only this chart's promoted lease counts.
            return !closed && state == BookState.READY && selected == market.venue()
                    && active != null && active.key().market().equals(market);
        }
    }

    boolean displays(MarketKey market) {
        synchronized (feed) {
            return holdsSelectedBook(market) && registry.latestBook(active).isPresent();
        }
    }

    public boolean accepts(MarketEvent.Trade event) {
        return accepts(event.key(), event.generation());
    }

    public boolean accepts(SubscriptionKey key, long generation) {
        synchronized (feed) {
            if (closed) return false;
            var lease = trades.get(key.market().venue());
            return lease.key().equals(key) && lease.isCurrent(generation);
        }
    }

    void onBook(SubscriptionKey key) {
        if (candidate != null && candidate.key().equals(key)) promoteIfReady();
    }

    private void promoteIfReady() {
        if (registry.latestBook(candidate).isEmpty()) return;
        registry.cancelWait(candidate.key(), this);
        var previous = active;
        active = candidate;
        candidate = null;
        state = BookState.READY;
        if (previous != null) previous.close();
    }

    void rejected(SubscriptionKey key) {
        if (candidate != null && candidate.key().equals(key)) {
            discardCandidate();
            state = BookState.REJECTED;
        }
    }

    void expire(long now) {
        if (candidate != null && registry.timedOut(candidate.key(), selectedAt, now)) {
            discardCandidate();
            state = BookState.TIMED_OUT;
        }
    }

    private void discardCandidate() {
        if (candidate == null) return;
        registry.cancelWait(candidate.key(), this);
        candidate.close();
        candidate = null;
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Chart closed");
    }

    @Override public void close() {
        synchronized (feed) {
            if (closed) return;
            closed = true;
            registry.remove(this);
            discardCandidate();
            if (active != null) active.close();
            trades.values().forEach(Lease::close);
        }
    }
}
