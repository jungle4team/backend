package com.stock.api.kis;

import com.stock.api.market.stream.MarketDataProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** Read-only to consumers. All zone views share the same market instant. */
final class ReplayClock extends Clock {
    private final AtomicReference<Instant> time;
    private final ZoneId zone;

    ReplayClock(Instant start) {
        this(new AtomicReference<>(Objects.requireNonNull(start)), MarketDataProvider.KST);
    }

    private ReplayClock(AtomicReference<Instant> time, ZoneId zone) {
        this.time = time;
        this.zone = Objects.requireNonNull(zone);
    }

    @Override public ZoneId getZone() { return zone; }
    @Override public Clock withZone(ZoneId zone) { return new ReplayClock(time, zone); }
    @Override public Instant instant() { return time.get(); }

    void advanceTo(Instant target) {
        if (target.isBefore(instant())) throw new IllegalArgumentException("Replay time went backwards");
        time.set(target);
    }
}
