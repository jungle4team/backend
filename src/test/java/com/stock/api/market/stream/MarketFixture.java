package com.stock.api.market.stream;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.recovery.MarketRecovery.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

public final class MarketFixture {
    public static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    public static final MarketKey SAMSUNG = new MarketKey("005930", MarketKey.Venue.KRX, DAY);
    public static final SubscriptionKey TRADES = new SubscriptionKey(42L, SAMSUNG, Channel.TRADE);
    public static final ZoneId KST = ZoneId.of("Asia/Seoul");
    public static final Instant OPEN = DAY.atTime(9, 0).atZone(KST).toInstant();
    public static final Status LIVE = new Status(Connection.CONNECTED, MarketPhase.REGULAR, Freshness.FRESH, true);

    private MarketFixture() {}

    public static MarketEvent.Trade trade(SubscriptionKey key, long generation, long second,
                                          long price, long volume, Status status) {
        var market = key.market();
        var time = OPEN.plusSeconds(second).atZone(KST).toLocalTime();
        var tick = new TradeTick(market.symbol(), market.tradingDay(), time, price, 1, volume,
                0, "20", "N", "0", "2", status.phase(), null, null);
        return new MarketEvent.Trade(key, generation, market.tradingDay().atTime(time).atZone(KST).toInstant(),
                status, tick);
    }

    public static MarketEvent.Trade trade(long second, long price, long volume) {
        return trade(TRADES, 1, second, price, volume, LIVE);
    }

    public static final class TestLease implements MarketSubscriptions.Lease {
        private final SubscriptionKey key;
        public boolean ready = true;
        private boolean closed;

        public TestLease(SubscriptionKey key) { this.key = key; }
        public SubscriptionKey key() { return key; }
        public boolean isCurrent(long generation) { return !closed && generation == 1; }
        public boolean canEvaluate(long generation) { return isCurrent(generation) && ready; }
        public void close() { closed = true; }
    }
}
