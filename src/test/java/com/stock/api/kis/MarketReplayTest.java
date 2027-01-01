package com.stock.api.kis;

import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.TradeTick;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.StringJoiner;

import static com.stock.api.market.recovery.MarketRecovery.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class MarketReplayTest implements KisFrames.Receiver {
    // Isolate the receipt-age gate from volume reconciliation, reconnects and stub REST timing.
    // This tape has relative arrival times only. A demo tape reconstructed from HHmmss loses precision.
    private static final LocalTime CONTINUOUS_END = LocalTime.of(15, 20);
    private final Silence oneSecond = new Silence(1000), fiveSeconds = new Silence(5000);
    private long lastTrade = -1, lastBook = -1, highVolume;
    private int regularRows;

    private static final class Silence {
        final long quietMs;
        long lastEnd = -1, blockedMs;
        int blocks;

        Silence(long quietMs) { this.quietMs = quietMs; }

        void until(long trade, long book, long next) {
            // Both quotes must be under 10 s and at least one must be under quietMs.
            long expiry = Math.min(Math.max(trade, book) + quietMs, Math.min(trade, book) + 10_000);
            long start = Math.max(expiry, Math.max(trade, book));
            if (start >= next) return;
            if (start > lastEnd) blocks++;
            blockedMs += next - start;
            lastEnd = next;
        }
    }

    private void observeArrival(boolean trade, LocalTime exchangeTime) {
        if (!exchangeTime.isBefore(CONTINUOUS_END)) return;
        regularRows++;
        if (lastTrade >= 0 && lastBook >= 0) {
            oneSecond.until(lastTrade, lastBook, now);
            fiveSeconds.until(lastTrade, lastBook, now);
        }
        if (trade) lastTrade = now;
        else lastBook = now;
    }

    private JsonNode expected;
    private int indicative, parsedTrades, parsedBooks, snapshotsAtIndicative;

    @Override public void pong(String payload) { fail(); }
    @Override public void ack(Channel channel, boolean success) { fail(); }

    private long value(String field) { return Long.parseLong(expected.get(field).asString()); }

    @Override public void trade(TradeTick tick) {
        parsedTrades++;
        assertEquals(value("stck_prpr"), tick.price());
        assertEquals(value("acml_vol"), tick.cumulativeVolume());
        assertEquals(value("cntg_vol"), tick.quantity());
        assertEquals(0, new java.math.BigDecimal(expected.get("prdy_ctrt").asString()).compareTo(tick.changePercent()));
        assertEquals(0, new java.math.BigDecimal(expected.get("cttr").asString()).compareTo(tick.tradeStrengthPercent()));
        assertEquals(value("vi_stnd_prc"), tick.viReferencePrice());
        assertEquals(LocalDate.of(2026, 12, 24), tick.date());
        assertEquals(MarketPhase.REGULAR, tick.phase());
        if (tick.cumulativeVolume() > highVolume) {
            observeArrival(true, tick.time());
            highVolume = tick.cumulativeVolume();
        }
        feed.trade(generation, tick);
    }

    @Override public void book(OrderBook book) {
        parsedBooks++;
        for (int i = 1; i <= 10; i++) {
            var ask = book.asks().get(i - 1);
            var bid = book.bids().get(i - 1);
            assertEquals(value("askp" + i), ask.price());
            assertEquals(value("askp_rsqn" + i), ask.quantity());
            assertEquals(value("bidp" + i), bid.price());
            assertEquals(value("bidp_rsqn" + i), bid.quantity());
        }
        assertEquals(value("total_askp_rsqn"), book.totalAskQuantity());
        assertEquals(value("total_bidp_rsqn"), book.totalBidQuantity());
        var ratio = book.quantityRatio();
        double ask = 100.0 * book.totalAskQuantity() / (book.totalAskQuantity() + book.totalBidQuantity());
        assertEquals(ask, ratio.askPercent().doubleValue(), 0.005001);
        assertEquals(100 - ask, ratio.bidPercent().doubleValue(), 0.005001);
        assertEquals(value("antc_cnpr"), book.expectedPrice());
        assertEquals(value("antc_cnqn"), book.expectedQuantity());
        assertEquals(value("acml_vol"), book.cumulativeVolume());
        feed.book(generation, book);
        if ("A".equals(expected.get("hour_cls_code").asString())) {
            if (indicative++ == 0) snapshotsAtIndicative = snapshots;
            assertEquals(snapshotsAtIndicative, snapshots);
            assertEquals(MarketPhase.AFTER_INDICATIVE, feed.status().phase());
            assertEquals(Freshness.FRESH, feed.status().freshness());
            assertEquals(Connection.CONNECTED, feed.status().connection());
            assertFalse(feed.canEvaluate(generation));
        } else {
            assertEquals(MarketPhase.REGULAR, book.phase());
            assertTrue(book.hasExecutableTop());
            observeArrival(false, book.time());
        }
    }

    long now, generation, volume;
    int connections, snapshots;
    final List<Long> opens = new ArrayList<>();
    MarketRecovery feed = new MarketRecovery(new Policy(5000, 10000, 30000, 5000), () -> now, LocalDate.of(2026, 12, 24));

    // The recording contains no socket events, ACKs or REST responses.
    // Simulate successful subscriptions and a snapshot at the last observed volume.
    void dispatch() {
        Command cmd;
        while ((cmd = feed.poll()) != null) {
            if (cmd.action() == Action.CONNECT_AND_SUBSCRIBE) opens.add(now);
            switch (cmd.action()) {
                case CONNECT_AND_SUBSCRIBE -> {
                    connections++;
                    generation = cmd.generation();
                    feed.subscribed(generation, Channel.TRADE, true);
                    feed.subscribed(generation, Channel.BOOK, true);
                }
                case FETCH_SNAPSHOT -> {
                    snapshots++;
                    feed.snapshot(cmd, volume);
                }
                case CLOSE -> assertFalse(feed.canEvaluate(generation));
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KIS_TICKS", matches = ".+")
    void delayedSnapshotBridgesRecordedBurst() throws Exception {
        var mapper = new ObjectMapper();
        generation = feed.poll().generation();
        feed.subscribed(generation, Channel.TRADE, true);
        feed.subscribed(generation, Channel.BOOK, true);
        Command request = feed.poll();
        long baseline = -1, start = -1;
        try (var in = Files.newBufferedReader(Path.of(System.getenv("KIS_TICKS")))) {
            String line;
            while ((line = in.readLine()) != null) {
                var event = mapper.readTree(line);
                expected = event.path("data");
                if (!"142348".equals(expected.path("stck_cntg_hour").asString(""))) continue;
                long at = Math.round(event.path("at").asDouble() * 1000);
                if (start < 0) {
                    start = at;
                    baseline = value("acml_vol") - value("cntg_vol");
                }
                now = at - start;
                var fields = new ArrayList<String>();
                expected.forEach(v -> fields.add(v.asString()));
                if (parsedTrades == 922) feed.snapshot(request, baseline);
                var tick = new KisQuote(fields.toArray(String[]::new), 0).trade();
                assertEquals(parsedTrades == 922, feed.trade(generation, tick));
                assertFalse(feed.canEvaluate(generation));
                parsedTrades++;
            }
        }
        assertEquals(923, parsedTrades);
        assertNull(feed.poll());
        assertEquals(State.RECOVERING, feed.state()); // still waiting for a fresh book
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KIS_TICKS", matches = ".+")
    void replayDecember24() throws Exception {
        var mapper = new ObjectMapper();
        int trades = 0, books = 0, reversals = 0;
        long previous = 0, nextPoll = 0, previousVolume = 0;
        List<Long> gaps = new ArrayList<>(), missing = new ArrayList<>();
        List<Long> resumes = new ArrayList<>();
        long waitingSince = -1;
        boolean wasLive = false;
        try (BufferedReader in = Files.newBufferedReader(Path.of(System.getenv("KIS_TICKS")))) {
            String line;
            while ((line = in.readLine()) != null) {
                JsonNode event = mapper.readTree(line);
                JsonNode data = event.get("data");
                assertEquals("005930", data.get("mksc_shrn_iscd").asString());
                long at = Math.round(event.get("at").asDouble() * 1000);
                assertTrue(at >= previous);
                boolean trade = event.get("type").asString().equals("trade");
                long cumulative = Long.parseLong(data.get("acml_vol").asString());
                long size = trade ? Long.parseLong(data.get("cntg_vol").asString()) : 0;
                if (previous == 0) volume = cumulative - size;
                while (nextPoll <= at) {
                    now = nextPoll;
                    dispatch();
                    if (now - previous >= 5000) assertFalse(feed.canEvaluate(generation));
                    nextPoll += 100;
                }
                now = at;
                if (at - previous >= 5000) {
                    assertTrue(wasLive);
                    assertFalse(feed.canEvaluate(generation));
                    gaps.add(at - previous);
                    assertTrue(trade);
                    missing.add(cumulative - previousVolume - size);
                    waitingSince = at;
                }
                if (trade) {
                    trades++;
                    if (cumulative < previousVolume) reversals++;
                    previousVolume = cumulative;
                    volume = Math.max(volume, cumulative);
                } else {
                    assertEquals("orderbook", event.get("type").asString());
                    books++;
                }
                expected = data;
                var wire = new StringJoiner("^");
                data.forEach(v -> wire.add(v.asString()));
                KisFrames.read((trade ? "0|H0STCNT0|001|" : "0|H0STASP0|001|") + wire, "005930", this);
                if (waitingSince >= 0 && feed.canEvaluate(generation)) {
                    resumes.add(at - waitingSince);
                    waitingSince = -1;
                }
                wasLive = feed.canEvaluate(generation);
                previous = at;
            }
        }
        System.out.printf("trades=%d books=%d gapsMs=%s missing=%s reversals=%d connects=%d snapshots=%d resumesMs=%s end=%s%n",
                trades, books, gaps, missing, reversals, connections, snapshots, resumes, feed.state());
        System.out.printf("indicative=%d final=%s%n", indicative, feed.status());
        for (var gate : List.of(oneSecond, fiveSeconds)) {
            System.out.printf("quietMs=%d channelMs=10000 rows=%d blocks=%d blockedMs=%d%n",
                    gate.quietMs, regularRows, gate.blocks, gate.blockedMs);
        }
        assertEquals(82_578, regularRows); // exclude 20 trades below the high-water mark and 439 closing books
        assertEquals(15, oneSecond.blocks);
        assertEquals(196_816, oneSecond.blockedMs);
        assertEquals(2, fiveSeconds.blocks);
        assertEquals(175_392, fiveSeconds.blockedMs);
        assertEquals(438, indicative);
        assertEquals(9, snapshots);
        assertEquals(State.OBSERVING, feed.state());
        assertEquals(trades, parsedTrades);
        assertEquals(books, parsedBooks);
        assertEquals(56118, trades);
        assertEquals(26919, books);
        assertEquals(List.of(73892L, 111496L), gaps);
        assertEquals(List.of(42725L, 44428L), missing);
        assertEquals(1, reversals);
        assertEquals(2, resumes.size());
        assertEquals(List.of(0L, 4669500L, 4701500L, 4914100L, 4946100L, 4980100L), opens);
        assertTrue(resumes.stream().allMatch(delay -> delay > 0 && delay < 1000));
        assertFalse(feed.canEvaluate(generation)); // only book updates at the end
    }
}
