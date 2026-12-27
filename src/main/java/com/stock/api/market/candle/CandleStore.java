package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import java.time.LocalTime;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

public interface CandleStore extends CandleHistory {
    Source source();
    /** Provisional updates must never overwrite a confirmed row. */
    void save(MinuteCandle row);
    /** Backfill may only promote provisional rows. Never delete other minutes or replace a confirmed row. */
    default void backfill(List<MinuteCandle> rows, BooleanSupplier allowed) {
        for (var row : rows) {
            if (!allowed.getAsBoolean()) throw new CancellationException();
            if (row.state() != MinuteCandle.State.CONFIRMED) throw new IllegalArgumentException("Unconfirmed history");
            save(row);
        }
        if (!allowed.getAsBoolean()) throw new CancellationException();
    }

    /** Atomically replace the complete inclusive range, including confirmed no-trade minutes. */
    void replace(MarketKey market, LocalTime from, LocalTime through, List<MinuteCandle> confirmed);
}
