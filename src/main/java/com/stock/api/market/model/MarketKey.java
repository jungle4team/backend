package com.stock.api.market.model;

import java.time.LocalDate;
import java.util.Objects;
import java.util.regex.Pattern;

/** Chart series identity. The venue comes from the subscribed feed, never MARKET_CLS_CODE. */
public record MarketKey(String symbol, Venue venue, LocalDate tradingDay) {
    public enum Venue { KRX, NXT, INTEGRATED }
    private static final Pattern SYMBOL = Pattern.compile("[0-9]{6}");

    public MarketKey {
        if (!SYMBOL.matcher(symbol).matches()) throw new IllegalArgumentException("Invalid stock symbol");
        Objects.requireNonNull(venue);
        Objects.requireNonNull(tradingDay);
    }
}
