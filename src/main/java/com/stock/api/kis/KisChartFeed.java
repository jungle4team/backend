package com.stock.api.kis;

import com.stock.api.market.candle.CandleStore;
import com.stock.api.market.candle.CandleTimeline;
import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketCandle;
import com.stock.api.market.stream.SubscriptionKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.web.MarketAccess;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** One shared live feed. Provider lifetime and each viewer’s login are checked independently. */
public final class KisChartFeed {
    private final KisMarketProvider provider;
    private final BooleanSupplier active;
    private final CandleStore store;
    private final CandleTimeline.HistoryRepair repair;
    private final KisMinuteHistory history;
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
        this.history = new KisMinuteHistory(provider.clock(), store, repair);
        day = LocalDate.now(provider.clock());
        this.channelMs = channelMs;
        if (store.source() != Source.LIVE || !available()) throw new IllegalArgumentException("Inactive live feed");
        worker.setRemoveOnCancelPolicy(true);
    }

    private boolean available() {
        return !worker.isShutdown() && day.equals(LocalDate.now(provider.clock())) && active.getAsBoolean();
    }

    /** The legacy verifiedAccountId argument identifies the server feed, never a viewer’s account. */
    public Optional<MarketAccess.Scope> scope(long verifiedAccountId, BooleanSupplier sessionValid) {
        return scope(verifiedAccountId, sessionValid, chart -> {});
    }

    Optional<MarketAccess.Scope> scope(long verifiedAccountId, BooleanSupplier sessionValid,
                                       java.util.function.Consumer<KisChartSubscription> opened) {
        if (provider.accountId() != verifiedAccountId) return Optional.empty();
        BooleanSupplier allowed = () -> available() && sessionValid.getAsBoolean();
        if (!allowed.getAsBoolean()) return Optional.empty();
        return Optional.of(new MarketAccess.Scope(verifiedAccountId, Source.LIVE, day, provider.clock(), channelMs,
                market -> {
                    if (!allowed.getAsBoolean()) throw new IllegalStateException("Revoked");
                    var chart = provider.openChart(market);
                    opened.accept(chart);
                    return chart;
                }, (market, before, limit) -> {
                    if (!day.equals(market.tradingDay()) || !allowed.getAsBoolean())
                        throw new IllegalStateException("Revoked");
                    var rows = history.before(market, before, limit, allowed);
                    if (!allowed.getAsBoolean()) throw new IllegalStateException("Revoked");
                    if (before.isPresent()) return rows;
                    // A second tab can subscribe between trades. Include the latest in-memory
                    // preview even when no further trade arrives during that minute.
                    var preview = provider.currentMinute(market);
                    if (preview.isEmpty()) return rows;
                    var merged = new TreeMap<LocalTime, MinuteCandle>();
                    for (var row : rows) merged.put(row.start(), row);
                    merged.merge(preview.get().start(), preview.get(), (old, next) ->
                            old.state() == MinuteCandle.State.CONFIRMED || old.volume() > next.volume() ? old : next);
                    while (merged.size() > limit) merged.pollFirstEntry();
                    return List.copyOf(merged.values());
                }, allowed));
    }

    void stop() { worker.shutdownNow(); }

    /** One series per upstream trade lease group. Never block the provider lock on REST or JDBC. */
    final class Series {
        private final ArrayBlockingQueue<MarketEvent.Trade> ticks = new ArrayBlockingQueue<>(8192);
        private final AtomicReference<Instant> missing = new AtomicReference<>();
        private final SubscriptionKey key;
        private final CandleTimeline timeline;
        private volatile MarketCandle latest;
        private long generation;
        private final ScheduledFuture<?> task;

        Series(SubscriptionKey subscription) {
            this.key = subscription;
            timeline = new CandleTimeline(subscription.market(), Source.LIVE, provider.clock(), Duration.ofSeconds(2),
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

        MarketCandle preview() { return latest; }

        void release() { task.cancel(true); }

        private void publish(MinuteCandle row) {
            requireActive();
            var event = new MarketCandle(key, generation, provider.clock().instant(), row);
            if (row.state() == MinuteCandle.State.PROVISIONAL) {
                if (latest != null && latest.generation() == generation && latest.candle().equals(row)) return;
                if (latest == null || !latest.candle().start().isAfter(row.start())) latest = event;
            } else if (latest != null && latest.candle().start().equals(row.start())) {
                latest = null;
            }
            provider.publishMinute(event);
        }

        private void requireActive() {
            if (!available() || task.isCancelled() || generation != provider.candleGeneration(key))
                throw new CancellationException();
        }

        private void flush() {
            try {
                if (!available() || task.isCancelled()) return;
                generation = provider.candleGeneration(key);
                if (generation == 0) return;
                // Batch at the existing one-second cadence. The socket callback only queues trades.
                var touched = new TreeSet<LocalTime>();
                int count = ticks.size();
                for (int i = 0; i < count; i++) {
                    var event = ticks.remove();
                    timeline.accept(event);
                    if (event.generation() == generation)
                        touched.add(event.tick().time().truncatedTo(ChronoUnit.MINUTES));
                }
                var from = missing.getAndSet(null);
                if (from != null) timeline.gap(from);
                for (var minute : touched) timeline.preview(minute).ifPresent(this::publish);
                requireActive();
                timeline.advance(this::publish);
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
