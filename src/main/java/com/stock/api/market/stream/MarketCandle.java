package com.stock.api.market.stream;

import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import java.time.Instant;
import java.util.Objects;

/** Full replacement of one minute on a specific trade lease, never an incremental volume. */
public record MarketCandle(SubscriptionKey key, long generation, Instant receivedAt, MinuteCandle candle) {
    public MarketCandle {
        Objects.requireNonNull(receivedAt);
        if (generation < 1 || key.channel() != Channel.TRADE || !key.market().equals(candle.market()))
            throw new IllegalArgumentException("Mismatched candle subscription");
    }
}
