package com.stock.api.market.stream;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import org.junit.jupiter.api.Test;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class MarketEventTest {
    @Test void subscriptionIdentityIncludesScopeMarketDateAndChannel() {
        assertEquals(TRADES, new SubscriptionKey(42L, new MarketKey("005930", Venue.KRX, DAY), Channel.TRADE));
        assertNotEquals(TRADES, new SubscriptionKey(43L, SAMSUNG, Channel.TRADE));
        assertNotEquals(TRADES, new SubscriptionKey(42L, SAMSUNG, Channel.BOOK));
        assertNotEquals(SAMSUNG, new MarketKey("005930", Venue.NXT, DAY));
        assertNotEquals(SAMSUNG, new MarketKey("005930", Venue.INTEGRATED, DAY));
        assertNotEquals(SAMSUNG, new MarketKey("005930", Venue.KRX, DAY.plusDays(1)));
        assertThrows(IllegalArgumentException.class, () -> new MarketKey("5930", Venue.KRX, DAY));
        assertThrows(IllegalArgumentException.class, () -> new SubscriptionKey(0L, SAMSUNG, Channel.BOOK));
    }

    @Test void invalidSourceCannotMislabelATick() {
        var tick = trade(1, 100, 1).tick();
        for (var key : new SubscriptionKey[] {
                new SubscriptionKey(42L, SAMSUNG, Channel.BOOK),
                new SubscriptionKey(42L, new MarketKey("000660", Venue.KRX, DAY), Channel.TRADE),
                new SubscriptionKey(42L, new MarketKey("005930", Venue.KRX, DAY.plusDays(1)), Channel.TRADE)}) {
            assertThrows(IllegalArgumentException.class, () -> new MarketEvent.Trade(key, 1, OPEN, LIVE, tick));
        }
    }
}
