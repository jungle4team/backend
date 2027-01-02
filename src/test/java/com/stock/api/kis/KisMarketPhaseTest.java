package com.stock.api.kis;

import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.recovery.MarketRecovery;
import java.time.LocalDate;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static com.stock.api.market.recovery.MarketRecovery.*;
import static org.junit.jupiter.api.Assertions.*;

class KisMarketPhaseTest implements KisFrames.Receiver {
    private long now;
    private final MarketRecovery feed = new MarketRecovery(new Policy(5000, 10000, 30000, 5000),
            () -> now, LocalDate.of(2026, 12, 24));
    private OrderBook latest;

    @Override public void trade(TradeTick tick) { feed.trade(1, tick); }
    @Override public void book(OrderBook book) { feed.book(1, book); latest = book; }
    @Override public void ack(Channel channel, boolean success) { fail(); }
    @Override public void pong(String payload) { fail(); }

    private void send(boolean trade, String hour, String halt, String market, String ask, String date) {
        String[] cells = new String[trade ? 47 : 63];
        Arrays.fill(cells, "0");
        cells[0] = "005930";
        cells[1] = "152000";
        cells[cells.length - 1] = market;
        if (trade) {
            cells[2] = "100";
            cells[12] = "1";
            cells[13] = "101";
            cells[33] = date;
            cells[34] = "20";
            cells[35] = halt;
            cells[43] = hour;
        } else {
            cells[2] = hour;
            cells[3] = ask;
            cells[13] = "99";
            cells[23] = cells[33] = "1";
        }
        KisFrames.read((trade ? "0|H0STCNT0|001|" : "0|H0STASP0|001|")
                + String.join("^", cells), "005930", this);
    }

    private void book(String hour, String ask) { send(false, hour, "", "2", ask, ""); }

    private void live() {
        feed.poll();
        assertEquals(Connection.CONNECTING, feed.status().connection());
        feed.opened(1);
        feed.subscribed(1, Channel.TRADE, true);
        feed.subscribed(1, Channel.BOOK, true);
        feed.snapshot(feed.poll(), 100);
        book("0", "100");
        send(true, "0", "N", "2", "", "20261224");
        assertTrue(feed.canEvaluate(1));
    }

    @Test void quoteOnlyPhaseDoesNotTriggerRecoveryOrPermitOrders() {
        live();
        for (now = 1000; now <= 60000; now += 1000) {
            book("A", "100");
            assertEquals(State.OBSERVING, feed.state());
            assertFalse(feed.canEvaluate(1));
            assertNull(feed.poll());
        }
        now += 5000;
        feed.heartbeat(1);
        assertEquals(Freshness.STALE, feed.status().freshness());
        assertEquals(Connection.CONNECTED, feed.status().connection());
        book("0", "100");
        assertFalse(feed.canEvaluate(1));
        assertEquals(Action.FETCH_SNAPSHOT, feed.poll().action());
    }

    @Test void lateSnapshotFailureCannotInterruptTheNextPhase() {
        live();
        now = 6000;
        book("0", "100");
        var before = feed.poll();
        assertEquals(Action.FETCH_SNAPSHOT, before.action());
        book("A", "100");
        book("0", "100");
        var after = feed.poll();
        assertFalse(feed.snapshotFailed(before));
        feed.snapshot(before, 555);
        assertEquals(Connection.CONNECTED, feed.status().connection());
        feed.snapshot(after, 101);
        assertFalse(feed.canEvaluate(1));
        book("0", "100");
        assertFalse(feed.canEvaluate(1));
        assertTrue(feed.trade(1, new TradeTick("005930", LocalDate.of(2026, 12, 24),
                java.time.LocalTime.of(15, 20, 1), 100, 1, 102, 100, "20", "N", "0", "2",
                MarketPhase.REGULAR, null, null)));
        assertTrue(feed.canEvaluate(1));
    }

    @Test void oneSidedBookStillCountsAsData() {
        live();
        book("0", "0");
        assertEquals(0, latest.asks().getFirst().price());
        assertEquals(99, latest.bids().getFirst().price());
        assertFalse(feed.canEvaluate(1));
        assertEquals(Freshness.FRESH, feed.status().freshness());
    }

    @Test void haltEvenAtUnchangedVolumeCannotBeRemovedByBookOrPriorDay() {
        live();
        send(true, "0", "Y", "2", "", "20261224");
        book("0", "100");
        send(true, "0", "N", "2", "", "20261223");
        assertEquals(MarketPhase.HALTED, feed.status().phase());
        assertFalse(feed.canEvaluate(1));
        now = 30000;
        assertEquals(Connection.DISCONNECTED, feed.status().connection());
    }

    @Test void marketCodesAreNotAssumedToMeanContinuousTrading() {
        live();
        book("B", "100");
        assertEquals(MarketPhase.PRE_OPEN_INDICATIVE, latest.phase());
        book("C", "100");
        assertEquals(MarketPhase.INDICATIVE_OR_VI, latest.phase());
        book("D", "100");
        assertEquals(MarketPhase.AFTER_HOURS_INDICATIVE, latest.phase());
        send(false, "0", "", "5", "100", "");
        assertEquals(MarketPhase.CLOSING, latest.phase());
        book("?", "100");
        assertEquals(MarketPhase.UNKNOWN, feed.status().phase());
        assertFalse(feed.canEvaluate(1));
    }
}
