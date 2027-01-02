package com.stock.api.briefing;

import com.stock.api.market.quote.KisQuoteSource;
import com.stock.api.market.quote.KisQuotes.Endpoint;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.market.quote.QuoteClientProvider;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static com.stock.api.briefing.PublicationQuoteService.*;
import static com.stock.api.briefing.PublicationQuoteService.Deferred.*;
import static com.stock.api.briefing.PublicationQuoteService.PriceType.*;
import static com.stock.api.market.quote.QuoteController.Basis.ORIGINAL;
import static java.time.format.DateTimeFormatter.BASIC_ISO_DATE;
import static org.junit.jupiter.api.Assertions.*;

/** 실제 시세 제공 코드와 KRX 달력으로 확인한다. 한투 응답과 시계만 대역이다. */
class PublicationQuoteRealCalendarTest {
    private static final String SYMBOL = "000001";
    private static final LocalDate FRIDAY = LocalDate.of(2026, 10, 16);
    private static final LocalDate MONDAY = FRIDAY.plusDays(3);
    private static final LocalDate TUESDAY = FRIDAY.plusDays(4);

    private final KrxSessions sessions = new KrxSessions(Map.of(
            FRIDAY, new KrxSessions.Hours(LocalTime.of(9, 0), LocalTime.of(15, 30)),
            TUESDAY, new KrxSessions.Hours(LocalTime.of(10, 0), LocalTime.of(15, 30))));
    private final TickingClock clock = new TickingClock();
    private final List<Endpoint> reads = new ArrayList<>();
    private final KisQuoteSource source = new KisQuoteSource(page -> {
        reads.add(page.endpoint());
        return JsonMapper.builder().build().valueToTree(page.endpoint() == Endpoint.HOLIDAY
                ? holidays(LocalDate.parse(page.query().get("BASS_DT"), BASIC_ISO_DATE))
                : fridayBar());
    }, sessions);
    private final QuoteClientProvider provider = (symbol, venue) -> Optional.of(source.bind(symbol, venue, clock));
    private final PublicationQuoteService service = new PublicationQuoteService(
            Optional.of(provider), Optional.of(sessions), clock);

    @Test void comparingNowIsNotDeferredByTheTimeTheLookupTakes() {
        var now = clock.set("2026-10-16T15:31:00+09:00");

        assertEquals(new Comparison(
                new Price(FRIDAY, OPEN, 9700, "KRW", ORIGINAL),
                new Price(FRIDAY, CLOSE, 10000, "KRW", ORIGINAL)),
                service.compareNow(SYMBOL, at("2026-10-16T12:00:00+09:00"), ORIGINAL));
        // 기준 시각을 직접 넘기면 조회도 그 시각까지 끝나야 한다.
        clock.set("2026-10-16T15:31:00+09:00");
        assertEquals(AFTER_CUTOFF, service.compare(SYMBOL, at("2026-10-16T12:00:00+09:00"), now, ORIGINAL));
    }

    @Test void comparingNowBeforeTheCloseDoesNotRequestBars() {
        clock.set("2026-10-16T14:00:00+09:00");

        assertEquals(PRICE_PENDING, service.compareNow(SYMBOL, at("2026-10-16T12:00:00+09:00"), ORIGINAL));
        assertEquals(AFTER_CUTOFF, service.compareNow(SYMBOL, at("2026-10-16T14:01:00+09:00"), ORIGINAL));
        assertEquals(List.of(Endpoint.HOLIDAY), reads);
    }

    @Test void intradayPublicationCannotBeComparedFromTheNextDay() {
        clock.set("2026-10-17T08:00:00+09:00");

        assertEquals(TRADING_DAY_UNKNOWN,
                service.compareNow(SYMBOL, at("2026-10-16T12:00:00+09:00"), ORIGINAL));
    }

    @Test void afterClosePublicationStaysDeferredWhileTheCalendarOnlyCoversToday() {
        var published = at("2026-10-16T16:30:00+09:00");

        clock.set("2026-10-16T17:00:00+09:00");
        assertEquals(PRICE_PENDING, service.compareNow(SYMBOL, published, ORIGINAL));
        // 다음 시가가 생긴 날에는 달력이 발표일을 더 이상 설명하지 않는다.
        clock.set("2026-10-20T10:02:00+09:00");
        assertEquals(TRADING_DAY_UNKNOWN, service.compareNow(SYMBOL, published, ORIGINAL));
        assertFalse(reads.contains(Endpoint.HISTORY));
    }

    private static OffsetDateTime at(String value) {
        return OffsetDateTime.parse(value);
    }

    private static Map<String, Object> holidays(LocalDate from) {
        var rows = from.datesUntil(from.plusDays(10)).map(day -> Map.of(
                "bass_dt", day.format(BASIC_ISO_DATE),
                "opnd_yn", day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY
                        || day.equals(MONDAY) ? "N" : "Y")).toList();
        return Map.of("rt_cd", "0", "output", rows);
    }

    private static Map<String, Object> fridayBar() {
        return Map.of("rt_cd", "0", "output1", Map.of(), "output2", List.of(Map.of(
                "stck_bsop_date", FRIDAY.format(BASIC_ISO_DATE), "stck_oprc", "9700", "stck_hgpr", "10300",
                "stck_lwpr", "9600", "stck_clpr", "10000", "acml_vol", "500")));
    }

    /** 실제 시계처럼 읽을 때마다 흐른다. */
    private static final class TickingClock extends Clock {
        private Instant now;

        OffsetDateTime set(String value) {
            var time = at(value);
            now = time.toInstant();
            return time;
        }

        @Override public Instant instant() {
            now = now.plusMillis(1);
            return now;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }
    }
}
