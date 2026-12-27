package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import java.time.LocalTime;
import java.util.List;

public interface CandleStore extends CandleHistory {
    Source source();
    /** Provisional updates must never overwrite a confirmed row. */
    void save(MinuteCandle row);
    /** Atomically replace the complete inclusive range, including confirmed no-trade minutes. */
    void replace(MarketKey market, LocalTime from, LocalTime through, List<MinuteCandle> confirmed);
}
