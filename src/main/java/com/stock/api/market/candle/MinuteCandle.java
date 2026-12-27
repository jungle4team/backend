package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import java.time.LocalTime;
import java.util.Objects;

/** One KST minute, keyed by (market, start). Corrections replace the whole row. */
public record MinuteCandle(MarketKey market, LocalTime start, long open, long high, long low,
                           long close, long volume, State state) {
    public enum State { PROVISIONAL, CONFIRMED }

    public MinuteCandle {
        Objects.requireNonNull(market);
        Objects.requireNonNull(state);
        if (start.getSecond() != 0 || start.getNano() != 0 || volume < 0
                || low <= 0 || low > Math.min(open, close) || high < Math.max(open, close))
            throw new IllegalArgumentException("Invalid minute candle");
    }
}
