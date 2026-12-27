package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;

/** Synchronous, local check. Called again after the order permit has been acquired. */
@FunctionalInterface
public interface LiveMarketHealth {
    boolean eligible(long userId, long accountId, MarketKey key);
}
