package com.stock.api.market.model;

import java.time.LocalTime;
import java.util.List;

public record OrderBook(String symbol, LocalTime time, List<Level> asks, List<Level> bids,
        long totalAskQuantity, long totalBidQuantity, long expectedPrice, long expectedQuantity,
        long cumulativeVolume, String hourCode, String marketCode, MarketPhase phase) {
    public record Level(long price, long quantity) {}

    public OrderBook {
        asks = List.copyOf(asks);
        bids = List.copyOf(bids);
        if (asks.size() != 10 || bids.size() != 10) throw new IllegalArgumentException("Expected 10 levels");
    }

    public boolean hasBothSides() {
        return asks.getFirst().price() > 0 && bids.getFirst().price() > 0;
    }

    /** Quoted prices alone cannot authorize evaluation without resting size and a positive spread. */
    public boolean hasExecutableTop() {
        Level ask = asks.getFirst();
        Level bid = bids.getFirst();
        return hasBothSides() && ask.price() > bid.price()
                && ask.quantity() > 0 && bid.quantity() > 0;
    }
}
