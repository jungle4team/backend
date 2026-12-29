package com.stock.api.kis;

import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.*;
import java.time.LocalTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.stock.api.market.stream.MarketFixture.*;
import static com.stock.api.market.model.MarketKey.Venue.*;
import static org.junit.jupiter.api.Assertions.*;

class SyntheticMarketTest {
    @Test void manyChartsShareOneTimelineAndReleaseOnlyTheFinalLease() {
        var events = new ArrayList<Object>();
        try (var room = new SyntheticMarket(DAY, events::add)) {
            var scope = room.scope();
            var first = scope.openChart().apply(SAMSUNG);
            var next = room.scope().openChart().apply(SAMSUNG);
            for (int i = 0; i <= 120; i++) room.step();
            var trades = events.stream().filter(MarketEvent.Trade.class::isInstance)
                    .map(MarketEvent.Trade.class::cast).toList();
            assertEquals(242, trades.size()); // 121 executions and 121 integrated copies
            assertEquals(121, events.stream().filter(MarketEvent.Book.class::isInstance).count());
            var key = new MarketKey(SAMSUNG.symbol(), INTEGRATED, DAY);
            var history = scope.history().before(key, Optional.empty(), 200);
            assertEquals(3, history.size());
            assertEquals(60, history.get(1).volume());
            assertEquals(MinuteCandle.State.CONFIRMED, history.get(1).state());
            assertEquals(1, history.getLast().volume());
            assertEquals(1, scope.history().before(key, Optional.of(LocalTime.of(9, 1)), 200).size());
            var krx = trades.stream().filter(t -> SAMSUNG.equals(t.key().market())).findFirst().orElseThrow();
            assertTrue(first.accepts(krx));
            assertTrue(next.accepts(krx));
            first.close();
            next.select(NXT);
            events.clear();
            room.step();
            assertEquals(NXT, next.view().book().orElseThrow().key().market().venue());
            // The old lease is retained until the new book is usable.
            events.clear();
            room.step();
            assertEquals(1, events.stream().filter(MarketEvent.Book.class::isInstance).count());
            next.close();
            events.clear();
            room.step();
            assertTrue(events.isEmpty());
            try (var fresh = scope.openChart().apply(SAMSUNG)) {
                assertFalse(fresh.accepts(krx));
            }
        }
    }
}
