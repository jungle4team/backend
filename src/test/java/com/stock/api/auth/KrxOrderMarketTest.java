package com.stock.api.auth;

import com.stock.api.market.stream.LiveMarketHealth;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.quote.KisQuoteSource;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.order.guard.LiveOrderGuard.Market;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.auth.KrxOrderMarket.ViBlock.*;
import static org.junit.jupiter.api.Assertions.*;

class KrxOrderMarketTest {
    private static final LocalDate DAY = LocalDate.of(2026,12,24);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final MarketKey KEY = new MarketKey("0001A0",MarketKey.Venue.KRX,DAY);
    private static final BrokerAccount ACCOUNT = new BrokerAccount(11);
    private final ObjectMapper json = new ObjectMapper();
    private String openDay = "Y", code = "20", halt = "N", bookTime = "100000";
    private String priceDate = "20261224", bookDate = "20261224";
    private String viRows = "[]";
    private boolean manual;
    private LiveMarketHealth.ManualStatus readiness = LiveMarketHealth.ManualStatus.DISCONNECTED;
    private boolean marketPrice;
    private boolean connected = true;
    private int calls;
    private KrxSessions sessions = new KrxSessions(Map.of(DAY,
            new KrxSessions.Hours(LocalTime.of(10,0),LocalTime.of(14,0))));

    private final KisQuoteSource.Reads reads = page -> {
            calls++;
            return json.readTree(switch (page.endpoint()) {
                case HOLIDAY -> """
                        {"rt_cd":"0","output":[{"bass_dt":"20261224","opnd_yn":"%s","bzdy_yn":"Y"}]}
                        """.formatted(openDay);
                case VI -> "{\"rt_cd\":\"0\",\"output\":" + viRows + "}";
                case PRICE -> """
                        {"rt_cd":"0","output":{"stck_shrn_iscd":"0001A0","stck_prpr":"70500","stck_oprc":"70000",
                        "stck_hgpr":"71000","stck_lwpr":"66000","acml_vol":"10","stck_mxpr":"90000",
                        "stck_llam":"50000","temp_stop_yn":"%s","stck_bsop_date":"%s"}}
                        """.formatted(halt,priceDate);
                case SESSION -> """
                        {"rt_cd":"0","output1":{"new_mkop_cls_code":"%s","aspr_acpt_hour":"%s"},
                        "output2":{"stck_shrn_iscd":"0001A0","stck_bsop_date":"%s"}}
                        """.formatted(code,bookTime,bookDate);
                default -> throw new AssertionError();
            });
    };

    private Supplier<Market> prepare(MarketKey key, LocalTime time) {
        var clock = Clock.fixed(DAY.atTime(time).atZone(KST).toInstant(),ZoneOffset.UTC);
        var rules = new LiveOrderController.Rules() {
            public boolean manualLimits() { return manual; }
            public boolean locked(long user, BrokerAccount target) { return false; }
            public LiveOrderController.Limits limits(long user, BrokerAccount target, MarketKey instrument, long limit) {
                return new LiveOrderController.Limits(true,100,50);
            }
        };
        LiveMarketHealth health = new LiveMarketHealth() {
            public boolean eligible(long user, MarketKey market) {
                return connected && user == 35 && KEY.equals(market);
            }
            public ManualStatus manualLimit(long user, MarketKey market) {
                assertEquals(35,user);
                assertEquals(key,market);
                return readiness;
            }
        };
        var service = new KrxOrderMarket(new KisQuoteSource(reads,sessions),sessions,Optional.of(health));
        if (marketPrice) return service.prepareMarketPrice(35,ACCOUNT,key,
                new LiveOrderController.Server(rules,clock,Duration.ofSeconds(3),null));
        return service.prepare(35,ACCOUNT,key,70000,
                new LiveOrderController.Server(rules,clock,Duration.ofSeconds(3),null));
    }

    private Market at(int hour, int minute, int second) {
        return prepare(KEY,LocalTime.of(hour,minute,second)).get();
    }

    @Test void manualLimitToleratesQuietBookButStillChecksTransportAndSession() {
        connected = false;
        readiness = LiveMarketHealth.ManualStatus.READY;
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
        manual = true;
        assertTrue(at(10,0,0).liveAndFresh());
        var key = new MarketKey(KEY.symbol(),MarketKey.Venue.KRX,DAY);
        var check = prepare(key,LocalTime.of(10,0,0));
        assertTrue(check.get().liveAndFresh());
        for (var status : LiveMarketHealth.ManualStatus.values()) {
            readiness = status;
            if (status == LiveMarketHealth.ManualStatus.READY || status == LiveMarketHealth.ManualStatus.BOOK_STALE
                    || status == LiveMarketHealth.ManualStatus.BOOK_EMPTY) {
                assertTrue(check.get().liveAndFresh());
                continue;
            }
            assertEquals("KRX_" + status.name(),assertThrows(KrxOrderMarket.ManualBlocked.class,check::get).code);
        }
        readiness = LiveMarketHealth.ManualStatus.READY;
        assertTrue(prepare(key,LocalTime.of(10,1,0)).get().liveAndFresh());
        manual = false;
        connected = true;
        assertThrows(IllegalStateException.class, () -> at(10,1,0));
    }

    @Test void manualDraftValidatesDailyBoundsBeforeReview() {
        var service = new KrxOrderMarket(new KisQuoteSource(reads,sessions),sessions,Optional.empty());
        var key = new MarketKey(KEY.symbol(),MarketKey.Venue.KRX,DAY);
        var clock = Clock.fixed(DAY.atTime(10,0).atZone(KST).toInstant(),ZoneOffset.UTC);
        for (long price : List.of(1L, 49900L, 70001L, 90100L))
            assertEquals("KRX_LIMIT", assertThrows(KrxOrderMarket.ManualBlocked.class,
                    () -> service.validateManualDraft(key, price, clock)).code);
        service.validateManualDraft(key, 70000, clock);
        assertEquals(6,calls);
    }

    @Test void usesSeoulSchedulePriceBoundsAndChecksFeedAgainAfterWaiting() {
        var prepared = prepare(KEY, LocalTime.of(10,0));
        var market = prepared.get();
        assertEquals(MarketPhase.REGULAR,market.phase());
        assertEquals(70500,market.lastPrice());
        assertEquals(50000,market.minPrice());
        assertEquals(90000,market.maxPrice());
        assertEquals(Instant.parse("2026-12-24T05:00:00Z"),market.sessionEnd());
        connected = false;
        assertThrows(IllegalStateException.class,prepared::get);
        assertEquals(4,calls);
    }

    @ParameterizedTest @ValueSource(strings={"N","", "?"})
    void closedOrMissingCalendarStopsBeforePrice(String flag) {
        openDay = flag;
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
        assertEquals(1,calls);
    }

    @Test void delayedOpeningEarlyClosingAndMissingScheduleDoNotUseDefaultTimes() {
        assertThrows(IllegalStateException.class,() -> at(9,59,59));
        assertThrows(IllegalStateException.class,() -> at(14,0,0));
        sessions = new KrxSessions(Map.of());
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
        assertEquals(3,calls);
    }

    @ParameterizedTest @ValueSource(strings={"10","21","30","49","00",""})
    void calendarAloneCannotAuthorizeTrading(String phase) {
        code = phase;
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
    }

    @Test void rejectsStaleFutureAndUndatedTimeWithoutCurrentFeed() {
        assertThrows(IllegalStateException.class,() -> at(10,0,3));
        bookTime = "100001";
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
        bookTime = "";
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
        bookTime = "100000";
        priceDate = bookDate = "";
        connected = false;
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
    }

    @Test void rejectsWrongDayVenueHaltAndInconsistentBusinessDates() {
        for (var key : List.of(new MarketKey(KEY.symbol(),MarketKey.Venue.NXT,DAY),
                new MarketKey(KEY.symbol(),MarketKey.Venue.KRX,DAY.minusDays(1))))
            assertThrows(IllegalStateException.class,() -> prepare(key,LocalTime.of(10,0)));
        assertEquals(0,calls);
        halt = "Y";
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
        halt = "";
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
        halt = "N";
        priceDate = "20261223";
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
        priceDate = "";
        bookDate = "20261223";
        assertThrows(IllegalStateException.class,() -> at(10,0,0));
    }

    @Test void marketPriceRequiresCurrentExplicitReleaseAndDoesNotReuseThePreviousObservation() {
        marketPrice = true;
        assertEquals(NO_HISTORY, assertThrows(KrxOrderMarket.InterruptedMarket.class, () -> at(10,0,0)).reason);
        String row = """
                [{"mksc_shrn_iscd":"0001A0","bsop_date":"20261224",
                 "cntg_vi_hour":"093000","vi_cncl_hour":"%s","vi_cls_code":"%s"}]
                """;
        viRows = row.formatted("093200","N");
        assertTrue(at(10,0,0).allowed());
        viRows = row.formatted("000000","Y");
        assertEquals(ACTIVE, assertThrows(KrxOrderMarket.InterruptedMarket.class, () -> at(10,0,0)).reason);
        viRows = row.formatted("000000","N");
        assertEquals(UNCONFIRMED, assertThrows(KrxOrderMarket.InterruptedMarket.class, () -> at(10,0,0)).reason);
        viRows = row.formatted("093200","N").replace("0001A0","005930");
        assertEquals(UNCONFIRMED, assertThrows(KrxOrderMarket.InterruptedMarket.class, () -> at(10,0,0)).reason);
        marketPrice = false;
        assertEquals(UNCONFIRMED, assertThrows(KrxOrderMarket.InterruptedMarket.class, () -> at(10,0,0)).reason);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void limitAllowsOnlySuccessfulEmptyOrReleasedHistory(boolean reviewed) {
        manual = reviewed;
        readiness = LiveMarketHealth.ManualStatus.READY;
        viRows = "[]";
        assertTrue(at(10,0,0).allowed());
        String row = """
                [{"mksc_shrn_iscd":"0001A0","bsop_date":"20261224",
                 "cntg_vi_hour":"093000","vi_cncl_hour":"%s","vi_cls_code":"%s"}]
                """;
        viRows = row.formatted("000000","Y");
        assertEquals(ACTIVE, assertThrows(KrxOrderMarket.InterruptedMarket.class, () -> at(10,0,0)).reason);
        for (var invalid : List.of("null", "{}", "[{}]", row.formatted("000000","N"))) {
            viRows = invalid;
            assertEquals(UNCONFIRMED, assertThrows(KrxOrderMarket.InterruptedMarket.class, () -> at(10,0,0)).reason);
        }
        viRows = row.formatted("093100","N");
        assertTrue(at(10,0,0).allowed());
    }
}
