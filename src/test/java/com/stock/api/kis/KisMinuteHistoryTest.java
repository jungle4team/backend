package com.stock.api.kis;

import com.stock.api.market.candle.*;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.market.candle.MinuteCandle.State.*;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class KisMinuteHistoryTest {
    private final Clock clock = Clock.fixed(OPEN.plusSeconds(185), ZoneOffset.UTC);
    private static final LocalTime FIRST = LocalTime.of(9, 0);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final CandleStore store = new CandleStore() {
        private final ReplayCandles rows = new ReplayCandles();
        @Override public Source source() { return Source.LIVE; }
        @Override public void save(MinuteCandle row) { rows.save(row); }
        @Override public void replace(MarketKey m, LocalTime f, LocalTime t, List<MinuteCandle> data) {
            fail("History must not overwrite a newer replacement");
        }
        @Override public List<MinuteCandle> before(MarketKey m, Optional<LocalTime> end, int limit) {
            return rows.before(m, end, limit);
        }
    };

    private static String row(LocalTime time) {
        return """
                {"stck_bsop_date":"20261224","stck_cntg_hour":"%s","stck_oprc":"97",
                 "stck_hgpr":"101","stck_lwpr":"96","stck_prpr":"100","cntg_vol":"2"}
                """.formatted(time.format(DateTimeFormatter.ofPattern("HHmmss")));
    }

    private static JsonNode page(String... rows) {
        return JSON.readTree("""
                {"rt_cd":"0","output1":{"stck_shrn_iscd":"005930"},"output2":[%s]}
                """.formatted(String.join(",",rows)));
    }

    private KisMinuteHistory history(KisMinuteRepair.Pages pages) {
        return new KisMinuteHistory(clock,store,new KisMinuteRepair(clock,pages));
    }

    @Test void coldEntryPagesBackwardsExcludingTheOpenBarAndNeverFillsQuietMinutes() {
        var calls = new ArrayList<LocalTime>();
        var history = history((key,cursor) -> {
            calls.add(cursor);
            return switch (calls.size()) {
                case 1 -> page(row(FIRST.plusMinutes(2)));
                case 2 -> page(row(FIRST), row(FIRST).replace("20261224","20261223"));
                case 3 -> page();
                default -> throw new AssertionError("Duplicate lookup");
            };
        });
        var rows = history.before(SAMSUNG,Optional.empty(),200,() -> true);
        assertEquals(List.of(FIRST.plusMinutes(2),FIRST.plusMinutes(1),FIRST.minusMinutes(1)),calls);
        assertEquals(List.of(FIRST,FIRST.plusMinutes(2)),rows.stream().map(MinuteCandle::start).toList());
        assertTrue(rows.stream().allMatch(r -> r.state()==CONFIRMED && r.volume()==2));
        assertEquals(rows,history.before(SAMSUNG,Optional.empty(),200,() -> true));
    }

    @Test void twoHundredBarsPlusEarlierPageUseExclusiveCursorAndIndependentMarkets() {
        var late = Clock.fixed(OPEN.plusSeconds(360*60 + 3),KST);
        var calls = new AtomicInteger();
        var history = new KisMinuteHistory(late,store,new KisMinuteRepair(late,(key,cursor) -> {
            calls.incrementAndGet();
            return page(IntStream.range(0,30).mapToObj(i -> row(cursor.minusMinutes(i))).toArray(String[]::new));
        }));
        var rows = history.before(SAMSUNG,Optional.empty(),200,() -> true);
        assertEquals(200,rows.size());
        assertEquals(7,calls.get());
        assertEquals(LocalTime.of(14,59),rows.getLast().start());
        var earlier = history.before(SAMSUNG,Optional.of(rows.getFirst().start()),3,() -> true);
        assertEquals(3,earlier.size());
        assertEquals(rows.getFirst().start().minusMinutes(1),earlier.getLast().start());
        var nxt = new MarketKey("005930", MarketKey.Venue.NXT, DAY);
        assertEquals(nxt,history.before(nxt,Optional.empty(),1,() -> true).getFirst().market());
        assertEquals(9,calls.get());
    }

    @Test void confirmedDatabaseRowsAreReusedAndDelayedRestCannotReplaceLiveConfirmation() {
        var newer = new MinuteCandle(SAMSUNG,FIRST.plusMinutes(2),101,110,95,105,30,CONFIRMED);
        var older = new MinuteCandle(SAMSUNG,FIRST,101,110,95,105,29,CONFIRMED);
        store.save(older);
        var history = history((key,cursor) -> {
            store.save(newer);
            return page(row(FIRST.plusMinutes(2)),row(FIRST.plusMinutes(1)),row(FIRST));
        });
        var result = history.before(SAMSUNG,Optional.empty(),3,() -> true);
        assertEquals(newer,result.getLast());
        assertEquals(older,result.getFirst());
        assertEquals(result,history((key,t) -> fail()).before(SAMSUNG,Optional.empty(),3,() -> true));
    }

    @Test void revocationAndFailedLaterPageLeaveNoPartialRows() {
        var allowed = new AtomicBoolean(true);
        var revoked = history((key,t) -> {
            allowed.set(false);
            return page(row(t));
        });
        assertThrows(CancellationException.class, () -> revoked.before(SAMSUNG,Optional.empty(),1,allowed::get));
        var invalid = history((key,t) -> t.equals(FIRST.plusMinutes(2)) ? page(row(t)) : page(row(t),row(t)));
        assertThrows(IllegalStateException.class,() -> invalid.before(SAMSUNG,Optional.empty(),2,() -> true));
        assertTrue(store.before(SAMSUNG,Optional.empty(),5).isEmpty());
    }

    @Test void rejectsWrongDateSymbolAndOutOfWindowRows() {
        var old = new MarketKey(SAMSUNG.symbol(), SAMSUNG.venue(), DAY.minusDays(1));
        assertThrows(CancellationException.class,() -> history((k,t) -> fail()).before(old,Optional.empty(),2,() -> true));
        var wrongSymbol = history((key,t) -> JSON.readTree(page(row(t)).toString().replace("005930","000660")));
        assertThrows(IllegalStateException.class,() -> wrongSymbol.before(SAMSUNG,Optional.empty(),1,() -> true));
        var future = history((key,t) -> page(row(t.plusMinutes(1))));
        assertThrows(IllegalStateException.class,() -> future.before(SAMSUNG,Optional.empty(),1,() -> true));
        assertTrue(store.before(SAMSUNG,Optional.empty(),5).isEmpty());
    }

    @Test void sharedTabsDoNotFetchTheSameSparseRangeTwice() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var history = history((key,t) -> {
            calls.incrementAndGet();
            entered.countDown();
            assertTrue(release.await(3,TimeUnit.SECONDS));
            return page();
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<List<MinuteCandle>> query = () -> history.before(SAMSUNG,Optional.empty(),200,() -> true);
            var first = executor.submit(query);
            assertTrue(entered.await(3,TimeUnit.SECONDS));
            var second = executor.submit(query);
            release.countDown();
            assertTrue(first.get(3,TimeUnit.SECONDS).isEmpty());
            assertTrue(second.get(3,TimeUnit.SECONDS).isEmpty());
            assertEquals(1,calls.get());
        }
    }
}
