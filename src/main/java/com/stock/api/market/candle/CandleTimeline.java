package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import com.stock.api.market.stream.MarketEvent;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import static com.stock.api.market.stream.MarketDataProvider.KST;
import static com.stock.api.market.candle.MinuteCandle.State.*;

/** One serial consumer per market and timeline. Run advance on its worker, never on the socket callback. */
public final class CandleTimeline {
    public interface HistoryRepair {
        /** Inclusive range. Empty means the source cannot yet prove the range is complete. */
        Optional<Repair> load(MarketKey market, LocalTime from, LocalTime through);
    }

    public record Repair(List<MinuteCandle> rows, long cumulativeEnd) {
        public Repair {
            rows = List.copyOf(rows);
            if (cumulativeEnd < 0) throw new IllegalArgumentException("Invalid volume");
        }
    }

    private final MarketKey market;
    private final Source source;
    private final Clock clock;
    private final Duration grace;
    private final TreeMap<Integer, MinuteTrades> pending = new TreeMap<>();
    private final HistoryRepair repair;
    private final CandleStore store;
    private int verified = -1;
    private int first = 1440;
    private int dirty = 1440;
    private long cumulative = -1;

    public CandleTimeline(MarketKey market, Source source, Clock clock, Duration grace,
                          HistoryRepair repair, CandleStore store) {
        this.market = Objects.requireNonNull(market);
        this.source = Objects.requireNonNull(source);
        this.clock = Objects.requireNonNull(clock);
        this.grace = Objects.requireNonNull(grace);
        if (grace.isNegative() || source != store.source()) throw new IllegalArgumentException("Wrong timeline");
        this.repair = Objects.requireNonNull(repair);
        this.store = store;
    }

    private static int index(LocalTime time) { return time.toSecondOfDay() / 60; }
    private static LocalTime time(int minute) { return LocalTime.ofSecondOfDay(minute * 60L); }

    public void accept(MarketEvent.Trade event) {
        if (event.source() != source || !market.equals(event.key().market()) || event.receivedAt().isAfter(clock.instant()))
            throw new IllegalArgumentException("Wrong feed or future frame");
        int minute = index(event.tick().time());
        if (minute <= verified) {
            if (event.tick().cumulativeVolume() > cumulative) dirty = Math.min(dirty, minute);
            return;
        }
        first = Math.min(first, minute);
        var existing = pending.get(minute);
        if (existing == null) pending.put(minute, new MinuteTrades(event));
        else existing.add(event);
    }

    /** A connection loss invalidates the unfinished interval, including minutes without a single tick. */
    public void gap(Instant at) {
        var local = at.atZone(KST);
        if (!market.tradingDay().equals(local.toLocalDate())) throw new IllegalArgumentException("Wrong day");
        int minute = index(local.toLocalTime());
        first = Math.min(first, minute);
        dirty = Math.min(dirty, verified < 0 ? first : Math.min(verified + 1, minute));
    }

    public Optional<MinuteCandle> preview(LocalTime minute) {
        return Optional.ofNullable(pending.get(index(minute))).map(MinuteTrades::preview);
    }

    /** Returns false when the closed interval is still provisional. Call again after the retry delay. */
    public boolean advance() {
        return advance(ignored -> {});
    }

    /** Notify only after the write succeeded and the timeline has accepted the full checkpoint. */
    public boolean advance(Consumer<MinuteCandle> committed) {
        Objects.requireNonNull(committed);
        var end = clock.instant().minus(grace).atZone(KST);
        int through = end.toLocalDate().isAfter(market.tradingDay()) ? 1439 : index(end.toLocalTime()) - 1;
        if (end.toLocalDate().isBefore(market.tradingDay()) || through < Math.min(first, dirty)) return true;
        int from = verified < 0 ? first : Math.min(verified + 1, dirty);
        if (from > through) return true;
        var closed = pending.subMap(from, true, through, true);
        // Quiet minutes are not a checkpoint. A later jump may require refetching them too.
        if (closed.isEmpty() && dirty > through) return true;
        long cursor = cumulative;
        boolean suspect = verified < 0 || dirty <= through;
        var confirmed = new ArrayList<MinuteCandle>();
        for (var entry : closed.entrySet()) {
            var bucket = entry.getValue();
            var row = bucket.preview();
            if (!bucket.continuousAfter(cursor)) suspect = true;
            cursor = bucket.cumulativeEnd();
            confirmed.add(new MinuteCandle(market, row.start(), row.open(), row.high(), row.low(),
                    row.close(), row.volume(), CONFIRMED));
        }
        List<MinuteCandle> saved = List.of();
        if (suspect) {
            var result = source == Source.LIVE ? repair.load(market, time(from), time(through)) : Optional.<Repair>empty();
            if (result.isEmpty() || !valid(result.get(), from, through, cursor, closed)) {
                for (var bucket : closed.values()) store.save(bucket.preview());
                if (source == Source.LIVE) return false;
                // A replay cannot use a live checkpoint. Leave the first/gapped bars provisional.
            } else {
                store.replace(market, time(from), time(through), result.get().rows());
                saved = result.get().rows();
                cursor = result.get().cumulativeEnd();
            }
        } else {
            for (var row : confirmed) store.save(row);
            saved = confirmed;
        }
        cumulative = cursor;
        verified = suspect ? through : closed.lastKey();
        if (dirty <= through) dirty = 1440;
        closed.clear();
        saved.stream().sorted(Comparator.comparing(MinuteCandle::start)).forEach(committed);
        return !suspect || source == Source.LIVE;
    }

    private boolean valid(Repair result, int from, int through, long observed, Map<Integer, MinuteTrades> closed) {
        if (result.cumulativeEnd() < Math.max(cumulative, observed)) return false;
        var seen = new HashSet<Integer>();
        long total = 0;
        for (var row : result.rows()) {
            int minute = index(row.start());
            if (!market.equals(row.market()) || row.state() != CONFIRMED || minute < from || minute > through
                    || !seen.add(minute)) return false;
            if (closed.containsKey(minute) && row.volume() < closed.get(minute).preview().volume()) return false;
            total = Math.addExact(total, row.volume());
        }
        return seen.containsAll(closed.keySet()) && total <= result.cumulativeEnd()
                && (cumulative < 0 || from <= verified || result.cumulativeEnd() - cumulative == total);
    }
}
