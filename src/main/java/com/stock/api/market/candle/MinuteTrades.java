package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.stream.MarketEvent;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.TreeMap;

/** One market minute in one provider timeline. Account ID is deliberately not a trade identity. */
public final class MinuteTrades {
    private final MarketKey market;
    private final LocalTime minute;
    private final TreeMap<Long, TradeTick> trades = new TreeMap<>();
    private long high, low = Long.MAX_VALUE, volume;
    private boolean conflict;

    public MinuteTrades(MarketEvent.Trade first) {
        market = first.key().market();
        minute = first.tick().time().truncatedTo(ChronoUnit.MINUTES);
        add(first);
    }

    public boolean add(MarketEvent.Trade event) {
        var t = event.tick();
        if (!market.equals(event.key().market()) || !minute.equals(t.time().truncatedTo(ChronoUnit.MINUTES))
                || t.price() <= 0 || t.quantity() <= 0 || t.cumulativeVolume() < t.quantity())
            throw new IllegalArgumentException("Invalid trade or candle key");
        var prior = trades.get(t.cumulativeVolume());
        if (prior != null) {
            if (prior.price() != t.price() || prior.quantity() != t.quantity() || !prior.time().equals(t.time()))
                conflict = true;
            return false;
        }
        volume = Math.addExact(volume, t.quantity());
        trades.put(t.cumulativeVolume(), t);
        high = Math.max(high, t.price());
        low = Math.min(low, t.price());
        return true;
    }

    public long cumulativeEnd() { return trades.lastKey(); }

    /** Check intermediate jumps too. A later overlap must not hide a missing trade. */
    public boolean continuousAfter(long previousVolume) {
        if (conflict || previousVolume < 0 || cumulativeEnd() - previousVolume != volume) return false;
        long cursor = previousVolume;
        for (var tick : trades.values()) {
            if (tick.cumulativeVolume() - cursor != tick.quantity()) return false;
            cursor = tick.cumulativeVolume();
        }
        return true;
    }

    public MinuteCandle preview() {
        return new MinuteCandle(market, minute, trades.firstEntry().getValue().price(), high, low,
                trades.lastEntry().getValue().price(), volume, MinuteCandle.State.PROVISIONAL);
    }
}
