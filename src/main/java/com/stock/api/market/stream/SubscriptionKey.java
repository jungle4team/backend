package com.stock.api.market.stream;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import java.util.Objects;

/** Internal only. Resolve accountId from a verified connection before sharing subscriptions. */
public record SubscriptionKey(Long accountId, MarketKey market, Channel channel, MarketDataProvider.Source source) {
    public SubscriptionKey(Long accountId, MarketKey market, Channel channel) {
        this(accountId, market, channel, MarketDataProvider.Source.LIVE);
    }

    public SubscriptionKey {
        if (accountId == null || accountId <= 0) throw new IllegalArgumentException("Invalid account");
        Objects.requireNonNull(market);
        Objects.requireNonNull(channel);
        Objects.requireNonNull(source);
    }
}
