package com.stock.api.kis;

import com.stock.api.market.candle.CandleStore;
import com.stock.api.market.candle.CandleTimeline;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.web.MarketAccess;
import java.time.*;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Owned by one live provider. The login layer supplies both account and per-session revocation checks. */
public final class KisChartFeed {
    private final KisMarketProvider provider;
    private final BooleanSupplier active;
    private final CandleStore store;
    private final CandleTimeline.HistoryRepair repair;
    private final LocalDate day;
    private final long channelMs;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("kis-minute").factory());

    KisChartFeed(KisMarketProvider provider, BooleanSupplier active, CandleStore store,
                 CandleTimeline.HistoryRepair repair, long channelMs) {
        this.provider = provider;
        this.active = Objects.requireNonNull(active);
        this.store = Objects.requireNonNull(store);
        this.repair = Objects.requireNonNull(repair);
        day = LocalDate.now(provider.clock());
        this.channelMs = channelMs;
        if (store.source() != Source.LIVE || !available()) throw new IllegalArgumentException("Inactive live feed");
        worker.setRemoveOnCancelPolicy(true);
    }

    private boolean available() {
        return !worker.isShutdown() && day.equals(LocalDate.now(provider.clock())) && active.getAsBoolean();
    }

    /** Call only after resolving the authenticated principal's own account on the server. */
    public Optional<MarketAccess.Scope> scope(long verifiedAccountId, BooleanSupplier sessionValid) {
        if (provider.accountId() != verifiedAccountId) return Optional.empty();
        BooleanSupplier allowed = () -> available() && sessionValid.getAsBoolean();
        if (!allowed.getAsBoolean()) return Optional.empty();
        return Optional.of(new MarketAccess.Scope(verifiedAccountId, Source.LIVE, day, provider.clock(), channelMs,
                market -> {
                    if (!allowed.getAsBoolean()) throw new IllegalStateException("Revoked");
                    return provider.openChart(market);
                }, (market, before, limit) -> {
                    if (!day.equals(market.tradingDay()) || !allowed.getAsBoolean())
                        throw new IllegalStateException("Revoked");
                    return store.before(market, before, limit);
                }, allowed));
    }

    void stop() { worker.shutdownNow(); }

    /** One series per upstream trade lease group. Never block the provider lock on REST or JDBC. */
    final class Series {
        private final ArrayBlockingQueue<MarketEvent.Trade> ticks = new ArrayBlockingQueue<>(8192);
        private final AtomicReference<Instant> missing = new AtomicReference<>();
        private final CandleTimeline timeline;
        private final ScheduledFuture<?> task;

        Series(MarketKey market) {
            timeline = new CandleTimeline(market, Source.LIVE, provider.clock(), Duration.ofSeconds(2),
                    (key, from, through) -> {
                        requireActive();
                        var rows = repair.load(key, from, through);
                        requireActive(); // A delayed checkpoint may return after release or revocation.
                        return rows;
                    }, store);
            task = worker.scheduleWithFixedDelay(this::flush, 1, 1, TimeUnit.SECONDS);
        }

        void trade(MarketEvent.Trade trade) {
            if (!ticks.offer(trade)) gap(trade.tick().date().atTime(trade.tick().time())
                    .atZone(provider.clock().getZone()).toInstant());
        }

        void gap(Instant at) {
            missing.accumulateAndGet(at, (prior, next) -> prior == null || next.isBefore(prior) ? next : prior);
        }

        void release() { task.cancel(true); }

        private void requireActive() {
            if (!available() || task.isCancelled()) throw new CancellationException();
        }

        private void flush() {
            try {
                if (!available() || task.isCancelled()) return;
                int count = ticks.size();
                for (int i = 0; i < count; i++) timeline.accept(ticks.remove());
                var from = missing.getAndSet(null);
                if (from != null) timeline.gap(from);
                if (available() && !task.isCancelled()) timeline.advance();
            } catch (CancellationException retired) {
                // Do not persist either confirmed or provisional rows from a retired lookup.
            } catch (RuntimeException failure) {
                // Retain pending bars for the next pass. Never log a broker URL, token or body.
                System.getLogger(KisChartFeed.class.getName()).log(System.Logger.Level.WARNING,
                        "Minute refresh failed ({0})", failure.getClass().getSimpleName());
            }
        }
    }
}
