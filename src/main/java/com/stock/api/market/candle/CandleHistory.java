package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

public interface CandleHistory {
    /** One trading day, oldest first, before the exclusive KST cursor. Empty cursor = end of day. */
    List<MinuteCandle> before(MarketKey market, Optional<LocalTime> exclusive, int limit);
}
