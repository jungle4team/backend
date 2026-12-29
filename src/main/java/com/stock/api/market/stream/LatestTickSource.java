package com.stock.api.market.stream;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery.Freshness;
import java.time.Instant;
import java.util.Optional;

/** Last accepted print for a subscribed symbol, venue and day. A lookup never refreshes its age. */
@FunctionalInterface
public interface LatestTickSource {
    Optional<MarketEvent.Trade> latestTick(MarketKey key);

    static Instant exchangeTime(MarketEvent.Trade event) {
        var tick = event.tick();
        return tick.date().atTime(tick.time()).atZone(MarketDataProvider.KST).toInstant();
    }

    static Freshness freshness(MarketEvent.Trade event, Instant now, long ttlMs) {
        var traded = exchangeTime(event);
        if (traded.isAfter(event.receivedAt()) || event.receivedAt().isAfter(now)
                || !now.isBefore(traded.plusMillis(ttlMs))) return Freshness.STALE;
        return event.status().freshness();
    }

    default Optional<MarketEvent.Trade> freshTick(MarketKey key, Instant now, long ttlMs) {
        return latestTick(key).filter(e -> e.key().market().equals(key) && freshness(e, now, ttlMs) == Freshness.FRESH);
    }
}
