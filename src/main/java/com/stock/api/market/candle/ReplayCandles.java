package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import java.time.LocalTime;
import java.util.*;

/** A fresh instance per replay room. */
public final class ReplayCandles implements CandleStore {
    private final Map<MarketKey, NavigableMap<LocalTime, MinuteCandle>> rows = new HashMap<>();
    @Override public Source source() { return Source.REPLAY; }

    @Override public synchronized void save(MinuteCandle row) {
        rows.computeIfAbsent(row.market(), ignored -> new TreeMap<>()).merge(row.start(), row,
                (old, next) -> old.state() == MinuteCandle.State.CONFIRMED ? old : next);
    }

    @Override public void replace(MarketKey market, LocalTime from, LocalTime through, List<MinuteCandle> confirmed) {
        throw new UnsupportedOperationException("Replay never backfills live history");
    }

    @Override public synchronized List<MinuteCandle> before(MarketKey market, Optional<LocalTime> exclusive, int limit) {
        if (limit < 1) throw new IllegalArgumentException("Invalid limit");
        var series = rows.get(market);
        if (series == null) return List.of();
        var range = exclusive.map(t -> series.headMap(t, false)).orElse(series);
        return range.descendingMap().values().stream().limit(limit).toList().reversed();
    }
}
