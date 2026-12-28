package com.stock.api.kis;

import com.stock.api.market.candle.CandleStore;
import com.stock.api.market.candle.CandleTimeline;
import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import java.io.IOException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

import static com.stock.api.market.candle.MinuteCandle.State.CONFIRMED;
import static com.stock.api.market.stream.MarketDataProvider.KST;

/** Per live account. Only a history worker waits for a REST page or another tab's lookup. */
final class KisMinuteHistory {
    private static final int MAX_BARS = 200;
    private static final int MAX_PAGES = 10;
    private record Query(MarketKey market, LocalTime end, int limit) {}

    private final Clock clock;
    private final CandleStore store;
    private final KisMinuteRepair pages;
    private final ReentrantLock[] locks = new ReentrantLock[32];
    // A short cache of *checked ranges*, not prices. Re-read the database after every lookup.
    private final Map<Query, Instant> checked = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Query, Instant> eldest) { return size() > 128; }
    });

    KisMinuteHistory(Clock clock, CandleStore store, CandleTimeline.HistoryRepair repair) {
        this.clock = clock;
        this.store = store;
        this.pages = repair instanceof KisMinuteRepair kis ? kis : null;
        Arrays.setAll(locks, i -> new ReentrantLock());
    }

    List<MinuteCandle> before(MarketKey market, Optional<LocalTime> before, int limit, BooleanSupplier allowed) {
        if (limit < 1 || limit > MAX_BARS) throw new IllegalArgumentException("Invalid history limit");
        BooleanSupplier valid = () -> !Thread.currentThread().isInterrupted() && allowed.getAsBoolean()
                && market.tradingDay().equals(LocalDate.now(clock.withZone(KST)));
        require(valid);
        if (pages == null || store.source() != Source.LIVE) return store.before(market, before, limit);
        var lock = locks[Math.floorMod(market.hashCode(), locks.length)];
        try {
            lock.lockInterruptibly();
            try {
                require(valid);
                // Use the same grace as the timeline. A minute that can still receive ticks stays out.
                var settled = clock.instant().minusSeconds(2).atZone(KST);
                if (!settled.toLocalDate().equals(market.tradingDay())) return List.of();
                var end = settled.toLocalTime().truncatedTo(ChronoUnit.MINUTES);
                if (before.isPresent() && before.get().isBefore(end)) end = before.get();
                if (end.equals(LocalTime.MIDNIGHT)) return List.of();
                var query = new Query(market, end, limit);
                if (!clock.instant().isBefore(checked.getOrDefault(query, Instant.MIN))) {
                    hydrate(query, valid);
                    checked.put(query, clock.instant().plusSeconds(30));
                }
                require(valid);
                var rows = store.before(market, Optional.of(end), limit);
                require(valid);
                return rows;
            } finally {
                lock.unlock();
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (IOException failure) {
            throw new IllegalStateException("Minute history unavailable");
        }
    }

    private static void require(BooleanSupplier valid) {
        if (!valid.getAsBoolean()) throw new CancellationException();
    }

    private void hydrate(Query query, BooleanSupplier valid) throws InterruptedException, IOException {
        var cached = store.before(query.market(), Optional.of(query.end()), query.limit());
        var byTime = new TreeMap<LocalTime, MinuteCandle>();
        for (var row : cached) byTime.put(row.start(), row);
        var additions = new TreeMap<LocalTime, MinuteCandle>();
        int cursor = query.end().toSecondOfDay() / 60 - 1;
        int requests = 0;
        int remaining = query.limit();
        while (cursor >= 0 && remaining > 0) {
            var time = LocalTime.ofSecondOfDay(cursor * 60L);
            var stored = byTime.get(time);
            if (stored != null && stored.state() == CONFIRMED) {
                cursor--;
                remaining--;
                continue;
            }
            require(valid);
            if (++requests > MAX_PAGES) throw new IOException("Minute history page limit");
            var page = pages.historyPage(query.market(), time);
            require(valid);
            if (page.isEmpty()) break;
            // Descending cursor proves progress. No empty bars for periods without trades.
            for (var row : page.reversed()) {
                if (remaining == 0) break;
                var existing = byTime.get(row.start());
                if (existing == null || existing.state() != CONFIRMED && row.volume() >= existing.volume())
                    additions.put(row.start(), row);
                remaining--;
            }
            cursor = page.getFirst().start().toSecondOfDay() / 60 - 1;
        }
        require(valid);
        if (!additions.isEmpty()) store.backfill(List.copyOf(additions.values()), valid);
    }
}
