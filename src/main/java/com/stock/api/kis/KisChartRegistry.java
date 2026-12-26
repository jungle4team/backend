package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery.Freshness;
import com.stock.api.market.recovery.MarketRecovery.Policy;
import com.stock.api.market.stream.*;
import com.stock.api.market.stream.MarketSubscriptions.Lease;
import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;
import static com.stock.api.market.stream.MarketDataProvider.KST;

/** Shared by live and recorded feeds. All access is serialized on the owning provider. */
final class KisChartRegistry {
    final MarketDataProvider feed;
    final long scope;
    private final LongSupplier millis;
    private final Policy policy;
    private final Set<KisChartSubscription> charts = new HashSet<>();
    private record CachedBook(MarketEvent.Book event, long seenAt) {}
    private final Map<SubscriptionKey, CachedBook> latest = new HashMap<>();

    KisChartRegistry(MarketDataProvider feed, long scope, Policy policy, LongSupplier millis) {
        this.feed = feed;
        this.scope = scope;
        this.policy = policy;
        this.millis = millis;
    }

    KisChartSubscription open(MarketKey initial) {
        var chart = new KisChartSubscription(this, initial);
        charts.add(chart);
        return chart;
    }

    void remove(KisChartSubscription chart) { charts.remove(chart); }
    long deadline() { return millis.getAsLong() + policy.responseMs(); }

    void expire() {
        long now = millis.getAsLong();
        for (var chart : charts) chart.expire(now);
    }

    void rejected(SubscriptionKey key) {
        for (var chart : charts) chart.rejected(key);
    }

    void book(MarketEvent.Book event) {
        latest.put(event.key(), new CachedBook(event, millis.getAsLong()));
        for (var chart : charts) chart.onBook(event.key());
    }

    void forget(SubscriptionKey key) { latest.remove(key); }

    Optional<MarketEvent.Book> latestBook(Lease lease) {
        var cached = latest.get(lease.key());
        if (cached == null || millis.getAsLong() - cached.seenAt() >= policy.channelMs()) return Optional.empty();
        var event = cached.event();
        if (!lease.isCurrent(event.generation()) || event.status().freshness() != Freshness.FRESH)
            return Optional.empty();
        var book = event.book();
        var ask = book.asks().getFirst();
        var bid = book.bids().getFirst();
        if (!book.hasBothSides() || ask.price() <= bid.price() || ask.quantity() <= 0 || bid.quantity() <= 0)
            return Optional.empty();
        var quotedAt = event.key().market().tradingDay().atTime(book.time()).atZone(KST).toInstant();
        var age = Duration.between(quotedAt, feed.clock().instant());
        if (quotedAt.isAfter(event.receivedAt()) || age.isNegative() || age.toMillis() >= policy.channelMs())
            return Optional.empty();
        return Optional.of(event);
    }

    void close() {
        List.copyOf(charts).forEach(KisChartSubscription::close);
        latest.clear();
    }
}
