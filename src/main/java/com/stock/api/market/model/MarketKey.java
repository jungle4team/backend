package com.stock.api.market.model;

import java.time.LocalDate;
import java.util.Objects;

/** Chart series identity. The venue comes from the subscribed feed, never MARKET_CLS_CODE. */
public record MarketKey(String symbol, Venue venue, LocalDate tradingDay) {
    public enum Venue { KRX, NXT, INTEGRATED }

    public MarketKey {
        if (!StockSymbol.valid(symbol)) throw new IllegalArgumentException("Invalid stock symbol");
        Objects.requireNonNull(venue);
        Objects.requireNonNull(tradingDay);
    }
}
