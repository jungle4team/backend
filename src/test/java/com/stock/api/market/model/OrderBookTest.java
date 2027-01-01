package com.stock.api.market.model;

import java.time.LocalTime;
import java.util.Collections;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OrderBookTest {
    private OrderBook.QuantityRatio ratio(long ask, long bid) {
        var levels = Collections.nCopies(10, new OrderBook.Level(0, 0));
        return new OrderBook("005930", LocalTime.NOON, levels, levels, ask, bid,
                0, 0, 0, "0", "2", MarketPhase.REGULAR).quantityRatio();
    }

    @Test void unavailableAndOneSidedAreDistinct() {
        assertNull(ratio(0, 0));
        assertNull(ratio(-1, 1));
        assertNull(ratio(1, -1));
        assertEquals(0, ratio(0, 100).askPercent().intValueExact());
        assertEquals(100, ratio(0, 100).bidPercent().intValueExact());
        assertEquals(100, ratio(50, 0).askPercent().intValueExact());
        assertEquals(0, ratio(50, 0).bidPercent().intValueExact());
    }

    @Test void roundingIsComplementaryEvenAtHalfStepsAndTotalsCannotOverflow() {
        var rounded = ratio(1, 31);
        assertEquals("3.13", rounded.askPercent().toPlainString());
        assertEquals("96.87", rounded.bidPercent().toPlainString());
        assertEquals(50, ratio(Long.MAX_VALUE, Long.MAX_VALUE).askPercent().intValueExact());
    }
}
