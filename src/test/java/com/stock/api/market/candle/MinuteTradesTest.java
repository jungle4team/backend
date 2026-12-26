package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.stream.SubscriptionKey;
import org.junit.jupiter.api.Test;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class MinuteTradesTest {
    @Test void sortsSameSecondTradesAndCountsDuplicateFromAnotherAccountOnce() {
        var bucket = new MinuteTrades(trade(1, 110, 12));
        bucket.add(trade(1, 100, 11));
        bucket.add(trade(2, 90, 13));
        bucket.add(trade(59, 105, 14));
        var other = new SubscriptionKey(43L, SAMSUNG, Channel.TRADE);
        assertFalse(bucket.add(trade(other, 1, 1, 110, 12, LIVE)));
        assertTrue(bucket.continuousAfter(10));
        assertEquals(new MinuteCandle(SAMSUNG, java.time.LocalTime.of(9, 0), 100, 110, 90, 105, 4,
                MinuteCandle.State.PROVISIONAL), bucket.preview());
        assertFalse(bucket.continuousAfter(9));
        assertFalse(bucket.add(trade(1, 999, 12)));
        assertFalse(bucket.continuousAfter(10));
    }

    @Test void rejectsDifferentMinuteAndMarketAndDetectsMissingVolume() {
        var bucket = new MinuteTrades(trade(1, 100, 10));
        bucket.add(trade(3, 103, 12));
        assertFalse(bucket.continuousAfter(9));
        assertThrows(IllegalArgumentException.class, () -> bucket.add(trade(60, 103, 13)));
        var nxt = new SubscriptionKey(42L, new MarketKey("005930", MarketKey.Venue.NXT, DAY), Channel.TRADE);
        assertThrows(IllegalArgumentException.class, () -> bucket.add(trade(nxt, 1, 2, 101, 11, LIVE)));
        bucket.add(trade(2, 101, 11));
        assertTrue(bucket.continuousAfter(9));
    }
}
