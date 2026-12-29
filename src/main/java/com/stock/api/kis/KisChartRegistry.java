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
    private final Map<SubscriptionKey, Set<KisChartSubscription>> waiting = new HashMap<>();
    // One send per shared live book. Queued and disconnected channels have no send time.
    private record BookRegistration(long sentAt, boolean acknowledged) {}
    private final Map<SubscriptionKey, BookRegistration> registrations = new HashMap<>();
    private final Map<SubscriptionKey, MarketEvent.Trade> ticks = new HashMap<>();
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
    long now() { return millis.getAsLong(); }

    void bookSent(SubscriptionKey key, long now) {
        registrations.put(key, new BookRegistration(now, false));
    }

    void bookAcknowledged(SubscriptionKey key) {
        registrations.computeIfPresent(key, (k, request) -> new BookRegistration(request.sentAt(), true));
    }

    void disconnected() { registrations.clear(); }

    boolean timedOut(SubscriptionKey key, long selectedAt, long now) {
        if (feed.source() == MarketDataProvider.Source.LIVE) {
            var request = registrations.get(key);
            if (request == null) return false;
            // Joining cannot extend the shared ACK deadline. Once accepted, each tab waits for its first book.
            selectedAt = request.acknowledged() ? Math.max(selectedAt, request.sentAt()) : request.sentAt();
        }
        return now - selectedAt >= policy.responseMs();
    }

    void awaitBook(SubscriptionKey key, KisChartSubscription chart) {
        waiting.computeIfAbsent(key, unused -> new HashSet<>()).add(chart);
    }

    void cancelWait(SubscriptionKey key, KisChartSubscription chart) {
        var group = waiting.get(key);
        if (group == null) return;
        group.remove(chart);
        if (group.isEmpty()) waiting.remove(key);
    }

    // Promotion, rejection and timeout remove the waiting registration during callbacks.
    private List<KisChartSubscription> candidates(SubscriptionKey key) {
        var group = waiting.get(key);
        return group == null ? List.of() : List.copyOf(group);
    }

    // Socket responses can arrive after a deadline but before the next scheduler tick.
    void expireWaiters(SubscriptionKey key, long now) {
        for (var chart : candidates(key)) chart.expire(now);
    }

    void expire() {
        if (waiting.isEmpty()) return;
        long now = millis.getAsLong();
        for (var chart : charts) chart.expire(now);
    }

    void rejected(SubscriptionKey key) {
        registrations.remove(key);
        for (var chart : candidates(key)) chart.rejected(key);
    }

    void book(MarketEvent.Book event) {
        latest.put(event.key(), new CachedBook(event, millis.getAsLong()));
        for (var chart : candidates(event.key())) chart.onBook(event.key());
    }

    void trade(MarketEvent.Trade event) {
        var key = event.key();
        var old = ticks.get(key);
        if (old != null && old.generation() > event.generation()) return;
        if (event.status().freshness() != Freshness.FRESH) {
            if (event.status().freshness() != Freshness.STALE) ticks.remove(key);
            return;
        }
        if (old != null && old.generation() == event.generation()
                && (event.tick().time().isBefore(old.tick().time())
                    || event.tick().cumulativeVolume() <= old.tick().cumulativeVolume())) return;
        ticks.put(key, event);
    }

    Optional<MarketEvent.Trade> latestTick(Lease lease) {
        return Optional.ofNullable(ticks.get(lease.key())).filter(e -> lease.isCurrent(e.generation()));
    }

    void forget(SubscriptionKey key) {
        registrations.remove(key);
        latest.remove(key);
        ticks.remove(key);
    }

    Optional<MarketEvent.Book> latestBook(Lease lease) {
        var cached = latest.get(lease.key());
        if (cached == null || millis.getAsLong() - cached.seenAt() >= policy.channelMs()) return Optional.empty();
        var event = cached.event();
        if (!lease.isCurrent(event.generation()) || event.status().freshness() != Freshness.FRESH)
            return Optional.empty();
        var book = event.book();
        if (!book.hasExecutableTop()) return Optional.empty();
        var quotedAt = event.key().market().tradingDay().atTime(book.time()).atZone(KST).toInstant();
        var age = Duration.between(quotedAt, feed.clock().instant());
        if (quotedAt.isAfter(event.receivedAt()) || age.isNegative() || age.toMillis() >= policy.channelMs())
            return Optional.empty();
        return Optional.of(event);
    }

    void close() {
        List.copyOf(charts).forEach(KisChartSubscription::close);
        registrations.clear();
        latest.clear();
        ticks.clear();
    }
}
