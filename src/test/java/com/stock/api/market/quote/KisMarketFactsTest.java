package com.stock.api.market.quote;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.quote.KisQuotes.Endpoint;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static java.time.format.DateTimeFormatter.BASIC_ISO_DATE;
import static org.junit.jupiter.api.Assertions.*;

class KisMarketFactsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-10-16T11:30:00+09:00");
    private static final LocalDate DAY = NOW.toLocalDate();

    private String record(int offset, String quantity) {
        return """
                {"stck_bsop_date":"%s","prsn_ntby_qty":"%s","frgn_ntby_qty":"-2","orgn_ntby_qty":"+1"}
                """.formatted(DAY.minusDays(offset).format(BASIC_ISO_DATE), quantity);
    }

    @Test void signedAggregatesUseLatestDistinctReportedDates() {
        var days = new ArrayList<String>();
        for (int i = 19; i >= 0; i--) days.add(record(i, "" + i));
        days.add(record(0, "0"));
        var result = KisMarketFacts.investors(JSON.readTree("[" + String.join(",", days) + "]"),
                "005930", Venue.KRX, NOW);
        assertEquals(DAY, result.asOf());
        assertEquals(new QuoteController.NetShares(0, -2, 1), result.oneDay());
        assertEquals(new QuoteController.NetShares(10, -10, 5), result.fiveDays());
        assertEquals(new QuoteController.NetShares(190, -40, 20), result.twentyDays());
    }

    @Test void gapsAndConflictsAreNotSilentlyReplaced() {
        var days = List.of(record(0,"10"), record(1,""), record(2,"2"), record(3,"2"), record(4,"2"), record(5,"2"));
        var result = KisMarketFacts.investors(JSON.readTree("[" + String.join(",", days) + "]"),
                "005930", Venue.KRX, NOW);
        assertEquals(10, result.oneDay().individual());
        assertNull(result.fiveDays());
        assertNull(result.twentyDays());
        assertThrows(IllegalArgumentException.class, () -> KisMarketFacts.investors(
                JSON.readTree("[" + record(0,"0") + "," + record(0,"5") + "]"), "005930", Venue.KRX, NOW));
    }

    @Test void latestViWinsAndUnknownIsNeverReportedAsReleased() {
        String start = """
                {"bsop_date":"20261016","mksc_shrn_iscd":"005930","cntg_vi_hour":"093000",
                 "vi_cncl_hour":"000000","vi_cls_code":"Y"}
                """;
        String end = start.replace("093000", "093200").replace("000000", "093400").replace("Y", "N");
        var latest = KisMarketFacts.vi(JSON.readTree("[" + end + "," + start + "]"), "005930", DAY, NOW);
        assertEquals(Boolean.FALSE, latest.active());
        assertEquals(LocalTime.of(9,34), latest.releasedAt().toLocalTime());
        var active = KisMarketFacts.vi(JSON.readTree("[" + start + "]"), "005930", DAY, NOW);
        assertEquals(Boolean.TRUE, active.active());
        assertNull(active.releasedAt());
        assertNull(KisMarketFacts.vi(JSON.readTree("[]"), "005930", DAY, NOW).active());
        assertNull(KisMarketFacts.vi(JSON.readTree("[" + start.replace("Y","X") + "]"), "005930", DAY, NOW).active());
        for (String invalid : List.of(start.replace("005930","000660"), start.replace("093000","120000"),
                start.replace("20261016","20261015"))) {
            assertThrows(IllegalArgumentException.class,
                    () -> KisMarketFacts.vi(JSON.readTree("[" + invalid + "]"), "005930", DAY, NOW));
        }
    }

    @Test void calendarUsesOpenDayOnlyAndReusesPublicDates() {
        var rows = JSON.readTree("""
                [{"bass_dt":"20261016","bzdy_yn":"Y","opnd_yn":"N"},
                 {"bass_dt":"20261019","opnd_yn":"Y"},
                 {"bass_dt":"20261017","opnd_yn":"N"},
                 {"bass_dt":"20261018","opnd_yn":"N"}]
                """);
        var cal = new KrxCalendar(Map.of(DAY.plusDays(3), LocalTime.of(10,0)));
        var result = cal.lookup(NOW, d -> rows);
        assertEquals(false, result.openDay());
        assertEquals(DAY.plusDays(3), result.nextTradingDay());
        assertEquals(OffsetDateTime.parse("2026-10-19T10:00:00+09:00"), result.nextRegularOpenAt());
        assertEquals(result, cal.lookup(NOW.plusMinutes(30), d -> fail()));
        assertNull(new KrxCalendar(Map.of()).lookup(NOW, d -> rows).nextRegularOpenAt());
        var missing = cal.lookup(NOW.plusDays(1), d -> JSON.readTree("""
                [{"bass_dt":"20261019","opnd_yn":"Y"}]
                """));
        assertNull(missing.openDay());
        assertNull(missing.nextTradingDay());
        assertNull(missing.nextRegularOpenAt());
        assertNull(cal.lookup(NOW.plusDays(1).plusMinutes(4).minusNanos(1), d -> fail()).openDay());
        assertTrue(cal.lookup(NOW.plusDays(1).plusMinutes(4), d -> JSON.readTree("""
                [{"bass_dt":"20261017","opnd_yn":"Y"}]
                """)).openDay());
    }

    @Test void sameDayCacheReevaluatesOpeningTimesUsingVerifiedSchedule() {
        var cal = new KrxCalendar(Map.of(DAY, LocalTime.of(9,0)));
        var before = cal.lookup(NOW.withHour(8), d -> JSON.readTree("""
                [{"bass_dt":"20261016","opnd_yn":"Y"}]
                """));
        assertEquals(NOW.withHour(9).withMinute(0), before.nextRegularOpenAt());
        assertNull(cal.lookup(NOW, d -> fail()).nextRegularOpenAt());
    }

    @Test void holidayAndViDoNotUseStockQuoteParameters() {
        var seen = new ArrayList<Endpoint>();
        var quotes = new KisQuotes((endpoint, query) -> {
            seen.add(endpoint);
            assertFalse(query.containsKey("FID_COND_MRKT_DIV_CODE"));
            if (endpoint == Endpoint.HOLIDAY) {
                assertEquals("CTCA0903R", endpoint.trId());
                assertEquals(Map.of("BASS_DT", QuoteController.now().toLocalDate().format(BASIC_ISO_DATE),
                        "CTX_AREA_NK", "", "CTX_AREA_FK", ""), query);
            } else {
                assertEquals("FHPST01390000", endpoint.trId());
                assertEquals("005930", query.get("FID_INPUT_ISCD"));
                assertEquals("20139", query.get("FID_COND_SCR_DIV_CODE"));
            }
            return JSON.readTree("{\"rt_cd\":\"0\",\"output\":[]}");
        }, "005930", Venue.KRX, new KrxCalendar(Map.of()));
        assertNull(quotes.calendar().openDay());
        assertNull(quotes.viStatus().active());
        assertEquals(List.of(Endpoint.HOLIDAY, Endpoint.VI), seen);
    }
}
