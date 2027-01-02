package com.stock.api.market.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalTime;
import java.util.List;

public record OrderBook(String symbol, LocalTime time, List<Level> asks, List<Level> bids,
        long totalAskQuantity, long totalBidQuantity, long expectedPrice, long expectedQuantity,
        long cumulativeVolume, String hourCode, String marketCode, MarketPhase phase) {
    public record Level(long price, long quantity) {}
    public record QuantityRatio(BigDecimal askPercent, BigDecimal bidPercent) {}

    @JsonProperty("quantityRatio")
    public QuantityRatio quantityRatio() {
        if (totalAskQuantity < 0 || totalBidQuantity < 0) return null;
        var ask = BigDecimal.valueOf(totalAskQuantity);
        var total = ask.add(BigDecimal.valueOf(totalBidQuantity));
        if (total.signum() == 0) return null;
        // Round once so even exact half steps add up to 100.00%.
        var askPercent = ask.movePointRight(2).divide(total, 2, RoundingMode.HALF_UP);
        return new QuantityRatio(askPercent, BigDecimal.valueOf(100).subtract(askPercent));
    }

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
