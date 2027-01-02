package com.stock.api.market.recovery;

import com.stock.api.market.model.MarketKey.Venue;
import static com.stock.api.market.recovery.MarketRecovery.*;
import static org.junit.jupiter.api.Assertions.*;

import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.TradeTick;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MarketRecoveryTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    long now;
    MarketRecovery feed = new MarketRecovery(new Policy(5000, 10000, 30000, 5000), () -> now, DAY);

    private TradeTick tick(long cumulative, long size) {
        return tickAt(LocalTime.NOON, cumulative, size);
    }

    private TradeTick tickAt(LocalTime time, long cumulative, long size) {
        return new TradeTick("005930", DAY, time, 100, size, cumulative,
                100, "20", "N", "0", "2", MarketPhase.REGULAR, null, null);
    }

    private OrderBook book() {
        return book(101, 99, 1, 1);
    }

    private OrderBook book(long ask, long bid, long askSize, long bidSize) {
        return bookAt(LocalTime.NOON, ask, bid, askSize, bidSize);
    }

    private OrderBook bookAt(LocalTime time, long ask, long bid, long askSize, long bidSize) {
        var asks = Collections.nCopies(10, new OrderBook.Level(ask, askSize));
        var bids = Collections.nCopies(10, new OrderBook.Level(bid, bidSize));
        return new OrderBook("005930", time, asks, bids, 10, 10, 0, 0, 100,
                "0", "2", MarketPhase.REGULAR);
    }

    private Command subscribe() {
        Command open = feed.poll();
        assertEquals(Action.CONNECT_AND_SUBSCRIBE, open.action());
        feed.subscribed(open.generation(), Channel.TRADE, true);
        feed.subscribed(open.generation(), Channel.TRADE, true);
        assertNull(feed.poll());
        feed.subscribed(open.generation(), Channel.BOOK, true);
        Command snapshot = feed.poll();
        assertEquals(Action.FETCH_SNAPSHOT, snapshot.action());
        return snapshot;
    }

    @ParameterizedTest
    @CsvSource({"NXT,15:40,3,N,true", "NXT,19:59:59,3,N,true", "KRX,16:00,3,N,false",
            "NXT,15:39:59,3,N,false", "NXT,20:00,3,N,false", "NXT,16:00,2,N,false", "NXT,16:00,3,Y,false"})
    void afterMarketRequiresMatchingVenueAndPrint(Venue venue, LocalTime time, String code, String halt, boolean usable) {
        var zone = ZoneId.of("Asia/Seoul");
        var clock = Clock.fixed(DAY.atTime(time).atZone(zone).toInstant(), zone);
        feed = new MarketRecovery(new Policy(5000, 10000, 30000, 5000), () -> now, DAY, Channel.TRADE, clock, venue);
        long id = feed.poll().generation();
        feed.subscribed(id, Channel.TRADE, true);
        feed.snapshot(feed.poll(), 100);
        if (venue == Venue.NXT) assertFalse(feed.synchronizedForLimit());
        feed.trade(id, new TradeTick("000660", DAY, time, 15000, 1, 101, 15000,
                "20", halt, "0", code, MarketPhase.AFTER_HOURS, null, null));
        assertEquals(usable, feed.synchronizedForLimit());
    }

    private void live() {
        Command snapshot = subscribe();
        assertFalse(feed.trade(1, tick(100, 1)));
        feed.snapshot(snapshot, 100);
        assertFalse(feed.canEvaluate(1));
        assertTrue(feed.book(1, book()));
        assertFalse(feed.canEvaluate(1));
        assertTrue(feed.trade(1, tick(105, 5)));
        assertTrue(feed.canEvaluate(1));
    }

    @Test void publishedPricesCanExistWithoutExecutableSize() {
        var quote = book(101, 99, 0, 0);
        assertTrue(quote.hasBothSides());
        assertFalse(quote.hasExecutableTop());
    }

    @ParameterizedTest
    @CsvSource({"99,101,1,1", "100,100,1,1", "101,99,0,1", "101,99,1,0", "101,99,1,-1", "101,0,1,1"})
    void invalidTopOfBookBlocksEvaluationUntilAValidQuoteArrives(long ask, long bid, long askSize, long bidSize) {
        live();
        assertTrue(feed.book(1, book(ask, bid, askSize, bidSize)));
        assertEquals(Freshness.FRESH, feed.status().freshness());
        assertFalse(feed.canEvaluate(1));
        assertTrue(feed.trade(1, tick(106, 1)));
        assertFalse(feed.canEvaluate(1));
        assertTrue(feed.book(1, book()));
        assertTrue(feed.canEvaluate(1));
        assertNull(feed.poll());
    }

    private void atExchangeTime(LocalTime time) {
        var kst = ZoneId.of("Asia/Seoul");
        var receipt = Clock.fixed(DAY.atTime(time).atZone(kst).toInstant(), kst);
        feed = new MarketRecovery(new Policy(5000, 10000, 30000, 5000), () -> now, DAY, receipt);
        feed.snapshot(subscribe(), 100);
    }

    @Test void snapshotBelowAnExpiredPrintCannotRestoreTheVolumeFence() {
        atExchangeTime(LocalTime.NOON.plusSeconds(12));
        assertFalse(feed.trade(1, tick(105, 1)));
        var refresh = feed.poll();
        assertNotNull(refresh);
        assertEquals(Action.FETCH_SNAPSHOT, refresh.action());
        assertFalse(feed.trade(1, tick(107, 1)));
        assertNull(feed.poll());
        feed.snapshot(refresh, 105);
        assertEquals(State.BACKOFF, feed.state());
        assertFalse(feed.canEvaluate(1));
    }

    @Test void delayedDeliveryConsumesTheRemainingFreshnessBudget() {
        atExchangeTime(LocalTime.NOON.plusSeconds(4));
        assertTrue(feed.trade(1, tick(101, 1)));
        assertTrue(feed.book(1, book()));
        now = 999;
        assertTrue(feed.canEvaluate(1));
        now++;
        assertFalse(feed.canEvaluate(1));
        assertEquals(Connection.CONNECTED, feed.status().connection());
    }

    @Test void onTimeBookCannotHideAnExpiredTradeAndViceVersa() {
        var at = LocalTime.NOON.plusSeconds(10);
        atExchangeTime(at);
        assertTrue(feed.book(1, bookAt(at, 101, 99, 1, 1)));
        feed.trade(1, tick(101, 1));
        assertFalse(feed.canEvaluate(1));
        atExchangeTime(at);
        assertTrue(feed.trade(1, tickAt(at, 101, 1)));
        feed.book(1, book());
        assertFalse(feed.canEvaluate(1));
    }

    @Test void futureFramesCannotAdvanceEitherTimeFence() {
        atExchangeTime(LocalTime.NOON);
        var future = LocalTime.NOON.plusSeconds(1);
        assertFalse(feed.trade(1, tickAt(future, 101, 1)));
        assertFalse(feed.book(1, bookAt(future, 101, 99, 1, 1)));
        assertTrue(feed.trade(1, tick(101, 1)));
        assertTrue(feed.book(1, book()));
        assertTrue(feed.canEvaluate(1));
    }

    @Test void heartbeatDoesNotMakePricesFresh() {
        live();
        now = 5000;
        feed.heartbeat(1);
        assertEquals(State.STALE, feed.state());
        assertFalse(feed.canEvaluate(1));
        assertFalse(feed.book(1, book()));
        Command refresh = feed.poll();
        feed.snapshot(refresh, 120);
        feed.trade(1, tick(123, 3));
        assertFalse(feed.canEvaluate(1));
        feed.book(1, book());
        assertTrue(feed.canEvaluate(1));
    }

    @Test void noSchedulerTickNeededToBlockStaleOrSingleChannel() {
        live();
        for (now = 1000; now < 10000; now += 1000) feed.book(1, book());
        assertFalse(feed.canEvaluate(1));
        assertEquals(State.STALE, feed.state());
    }

    @Test void failedSubscriptionTimeoutAndBackoff() {
        feed.poll();
        feed.subscribed(1, Channel.BOOK, false);
        assertEquals(Action.CLOSE, feed.poll().action());
        now = 999;
        assertNull(feed.poll());
        now = 1000;
        assertEquals(2, feed.poll().generation());
        now += 5000;
        assertEquals(Action.CLOSE, feed.poll().action());
        now += 1999;
        assertNull(feed.poll());
        now++;
        Command cmd = subscribe();
        now += 5000;
        feed.snapshot(cmd, 110);
        assertEquals(State.BACKOFF, feed.state());
    }

    @Test void oldSocketAndOldSnapshotCannotRestoreReadiness() {
        live();
        feed.disconnected(1);
        assertFalse(feed.canEvaluate(1));
        feed.poll();
        now += 1000;
        Command current = subscribe();
        feed.disconnected(1);
        feed.snapshot(current, 105);
        assertFalse(feed.trade(1, tick(106, 1)));
        assertFalse(feed.book(1, book()));
        feed.trade(2, tick(106, 1));
        feed.book(2, book());
        assertTrue(feed.canEvaluate(2));
        assertFalse(feed.canEvaluate(1));
        assertFalse(feed.trade(2, tick(110, 1)));
        Command refresh = feed.poll();
        feed.snapshot(current, 110);
        assertFalse(feed.trade(2, tick(111, 1)));
        feed.snapshot(refresh, 104);
        assertEquals(State.BACKOFF, feed.state());
    }

    @Test void duplicateAndReversedTradesDoNotRenewFreshness() {
        live();
        now = 4999;
        assertFalse(feed.trade(1, tick(105, 5)));
        assertFalse(feed.trade(1, tick(104, 1)));
        now++;
        assertFalse(feed.canEvaluate(1));
    }

    @Test void rejectedTradesDoNotAdvanceTheExchangeTimeFence() {
        live();
        var later = LocalTime.NOON.plusSeconds(2);
        assertFalse(feed.trade(1, tickAt(later, 105, 5))); // duplicate
        assertFalse(feed.trade(1, tickAt(later, 106, 0))); // invalid size
        assertTrue(feed.trade(1, tickAt(LocalTime.NOON.plusSeconds(1), 106, 1)));
        assertFalse(feed.trade(1, tickAt(LocalTime.NOON, 107, 1))); // true reversal
        assertTrue(feed.trade(1, tickAt(later, 107, 1)));
        assertTrue(feed.canEvaluate(1));
    }

    @Test void volumeGapDoesNotPoisonTimeAfterSnapshotRepair() {
        live();
        assertFalse(feed.trade(1, tickAt(LocalTime.NOON.plusSeconds(2), 120, 1)));
        assertFalse(feed.canEvaluate(1));
        feed.snapshot(feed.poll(), 120);
        assertTrue(feed.book(1, book()));
        assertTrue(feed.trade(1, tickAt(LocalTime.NOON.plusSeconds(1), 121, 1)));
        assertTrue(feed.canEvaluate(1));
    }

    @Test void stoppedSessionCannotReconnect() {
        live();
        feed.stop();
        assertEquals(Action.CLOSE, feed.poll().action());
        now += 60000;
        assertNull(feed.poll());
        assertFalse(feed.canEvaluate(1));
    }

    @Test void marketSilenceWithHeartbeatsDoesNotCauseReconnect() {
        live();
        for (now = 10000; now <= 120000; now += 10000) {
            feed.heartbeat(1);
            assertNull(feed.poll());
            assertEquals(State.STALE, feed.state());
        }
        assertFalse(feed.trade(1, tick(120, 15)));
        assertEquals(Action.FETCH_SNAPSHOT, feed.poll().action());
    }

    @Test void recoveryNeedsBothChannelsEvenAfterSuccessfulSnapshot() {
        live();
        now = 6000;
        feed.book(1, book());
        feed.snapshot(feed.poll(), 110);
        for (now = 7000; now <= 120000; now += 1000) {
            feed.book(1, book());
            assertFalse(feed.canEvaluate(1));
            assertNull(feed.poll());
        }
        assertTrue(feed.trade(1, tick(111, 1)));
        assertTrue(feed.canEvaluate(1));
    }

    @Test void slowSnapshotMustNotResumeOnAnUnverifiedJump() {
        live();
        assertFalse(feed.trade(1, tick(120, 1)));
        Command request = feed.poll();
        assertFalse(feed.trade(1, tick(150, 29)));
        feed.snapshot(request, 120);
        feed.book(1, book());
        assertFalse(feed.trade(1, tick(151, 1)));
        assertFalse(feed.canEvaluate(1));
        assertEquals(Action.FETCH_SNAPSHOT, feed.poll().action());
    }

    @Test void bufferedTradesBridgeSlowSnapshotButCannotTriggerOrders() {
        live();
        assertFalse(feed.trade(1, tick(120, 1)));
        Command request = feed.poll();
        for (long amount : new long[]{121, 122, 123, 123, 124}) {
            assertFalse(feed.trade(1, tick(amount, 1)));
        }
        assertFalse(feed.book(1, book()));
        feed.snapshot(request, 122);
        assertFalse(feed.trade(1, tick(124, 1)));
        assertTrue(feed.trade(1, tick(125, 1)));
        assertFalse(feed.canEvaluate(1));
        assertTrue(feed.book(1, book()));
        assertTrue(feed.canEvaluate(1));
        assertNull(feed.poll());
    }

    @Test void overflowRetiresRequestAndRequiresNewBaseline() {
        Command old = subscribe();
        long end = MarketRecovery.BUFFER_LIMIT + 1;
        for (long i = 1; i <= end; i++) assertFalse(feed.trade(1, tick(i, 1)));
        Command next = feed.poll();
        assertNotEquals(old, next);
        feed.snapshot(old, end + 100);
        assertFalse(feed.snapshotFailed(old));
        feed.snapshot(next, end);
        feed.book(1, book());
        assertFalse(feed.canEvaluate(1));
        assertTrue(feed.trade(1, tick(end + 1, 1)));
        assertTrue(feed.canEvaluate(1));
    }

    @Test void disconnectedBufferCannotLeakOrAllowOlderSnapshot() {
        subscribe();
        feed.trade(1, tick(110, 1));
        feed.disconnected(1);
        feed.poll();
        now += 1000;
        feed.snapshot(subscribe(), 109);
        assertEquals(State.BACKOFF, feed.state());
    }

    @Test void backoffIsCappedAndIndependentAcrossSessions() {
        live();
        MarketRecovery other = new MarketRecovery(new Policy(5000, 10000, 30000, 5000), () -> now, DAY);
        long id = other.poll().generation();
        assertFalse(other.canEvaluate(id));
        assertTrue(feed.canEvaluate(1));
        for (long delay : new long[]{1000, 2000, 4000, 8000, 16000, 30000, 30000}) {
            other.disconnected(id);
            assertEquals(Action.CLOSE, other.poll().action());
            now += delay - 1;
            assertNull(other.poll());
            now++;
            id = other.poll().generation();
        }
    }

    @Test void independentTradeUsesOnlyTradeBaselineAndChecksContinuityAfterSilence() {
        var policy = new Policy(5000, 10000, 30000, 5000);
        feed = new MarketRecovery(policy, () -> now, DAY, Channel.TRADE);
        long id = feed.poll().generation();
        feed.subscribed(id, Channel.BOOK, false);
        assertEquals(State.SUBSCRIBING, feed.state());
        feed.subscribed(id, Channel.TRADE, true);
        var initial = feed.poll();
        assertEquals(Action.FETCH_SNAPSHOT, initial.action());
        assertFalse(feed.trade(id, tick(101, 1)));
        feed.snapshot(initial, 100);
        assertTrue(feed.trade(id, tick(102, 1)));
        assertEquals(State.LIVE, feed.state());
        assertFalse(feed.canEvaluate(id));
        assertFalse(feed.book(id, book()));
        now = 12000;
        feed.heartbeat(id);
        assertEquals(State.STALE, feed.state());
        assertTrue(feed.trade(id, tick(103, 1)));
        assertNull(feed.poll());
        assertFalse(feed.trade(id, tick(105, 1)));
        var repair = feed.poll();
        assertEquals(Action.FETCH_SNAPSHOT, repair.action());
        feed.snapshot(repair, 105);
        assertTrue(feed.trade(id, tick(106, 1)));
        assertEquals(Freshness.FRESH, feed.status().freshness());
    }

    @Test void independentBookRecoversOnFirstFrameWithoutTradeOrRest() {
        feed = new MarketRecovery(new Policy(5000, 10000, 30000, 5000), () -> now, DAY, Channel.BOOK);
        long id = feed.poll().generation();
        feed.subscribed(id, Channel.BOOK, true);
        assertNull(feed.poll());
        assertFalse(feed.trade(id, tick(100, 1)));
        assertTrue(feed.book(id, book()));
        assertEquals(Freshness.FRESH, feed.status().freshness());
        assertFalse(feed.canEvaluate(id));
        feed.disconnected(id);
        assertEquals(Action.CLOSE, feed.poll().action());
        now = 1000;
        long next = feed.poll().generation();
        feed.subscribed(next, Channel.BOOK, true);
        assertFalse(feed.book(id, book()));
        assertEquals(Freshness.RECOVERING, feed.status().freshness());
        assertTrue(feed.book(next, book()));
        assertEquals(State.LIVE, feed.state());
        assertNull(feed.poll());
    }
}
