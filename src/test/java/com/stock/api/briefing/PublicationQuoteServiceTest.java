package com.stock.api.briefing;

import com.stock.api.common.exception.AccessDenied;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.market.quote.QuoteClientProvider;
import com.stock.api.market.quote.QuoteController.Basis;
import com.stock.api.market.quote.QuoteController.Candle;
import com.stock.api.market.quote.QuoteController.History;
import com.stock.api.market.quote.QuoteController.MarketCalendar;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.briefing.PublicationQuoteService.*;
import static com.stock.api.briefing.PublicationQuoteService.Deferred.*;
import static com.stock.api.briefing.PublicationQuoteService.PriceType.*;
import static com.stock.api.market.model.MarketKey.Venue.KRX;
import static com.stock.api.market.model.MarketKey.Venue.NXT;
import static com.stock.api.market.quote.QuoteController.Basis.*;
import static com.stock.api.market.quote.QuoteController.Period.DAILY;
import static com.stock.api.market.quote.QuoteController.Period.WEEKLY;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

class PublicationQuoteServiceTest {
    private static final String SYMBOL = "000001";
    private static final LocalDate FRIDAY = LocalDate.of(2026, 10, 16);
    private static final LocalDate MONDAY = FRIDAY.plusDays(3);
    private static final LocalDate TUESDAY = FRIDAY.plusDays(4);
    private static final OffsetDateTime PUBLISHED = OffsetDateTime.parse("2026-10-16T16:30:00+09:00");
    private static final OffsetDateTime OPEN_AT = OffsetDateTime.parse("2026-10-20T10:00:00+09:00");
    private static final OffsetDateTime AS_OF = OPEN_AT.plusMinutes(2);
    private static final Candle FRIDAY_BAR = new Candle(FRIDAY, 9700, 10300, 9600, 10000, 500);
    private static final Candle TUESDAY_BAR = new Candle(TUESDAY, 10500, 10600, 10400, 10450, 70);

    // 합성 일정. 금요일 달력의 '다음 거래일'이 화요일이므로 월요일 휴장도 확인된 사례다.
    // 지금 KrxCalendar는 화요일에 금요일 달력을 주지 않는다. 이 장후 비교는 날짜를 지정하는 거래일 조회가
    // 생긴 뒤의 계약이며, 현재 동작은 PublicationQuoteRealCalendarTest에서 확인한다.
    private final KrxSessions sessions = new KrxSessions(Map.of(
            FRIDAY, new KrxSessions.Hours(LocalTime.of(9, 0), LocalTime.of(15, 30)),
            TUESDAY, new KrxSessions.Hours(LocalTime.of(10, 0), LocalTime.of(15, 30))));
    private final QuoteClientProvider provider = mock(QuoteClientProvider.class);
    private final QuoteClientProvider.Client client = mock(QuoteClientProvider.Client.class);
    private final PublicationQuoteService service = new PublicationQuoteService(
            Optional.of(provider), Optional.of(sessions));

    @BeforeEach void authorizeAndSupplyFridaySnapshot() {
        when(provider.forCurrentUser(SYMBOL, KRX)).thenReturn(Optional.of(client));
        when(client.calendar()).thenReturn(new MarketCalendar(KRX, FRIDAY, true, TUESDAY,
                OPEN_AT, PUBLISHED.withHour(11)));
    }

    private static History history(Basis basis, OffsetDateTime fetchedAt, Candle... bars) {
        return new History(SYMBOL, KRX, DAILY, basis, FRIDAY, TUESDAY, List.of(bars), fetchedAt);
    }

    @ParameterizedTest
    @EnumSource(Basis.class)
    void comparesFridayCloseWithFirstConfirmedTuesdayOpenUsingOneBasis(Basis basis) {
        long close = basis == ORIGINAL ? 10000 : 5000;
        long open = basis == ORIGINAL ? 10500 : 5250;
        var friday = new Candle(FRIDAY, close - 200, close + 300, close - 300, close, 500);
        var tuesday = new Candle(TUESDAY, open, open + 100, open - 100, open - 50, 70);
        when(client.history(DAILY, basis, FRIDAY, TUESDAY))
                .thenReturn(history(basis, AS_OF, friday, tuesday));

        assertEquals(new Comparison(
                new Price(FRIDAY, CLOSE, close, "KRW", basis),
                new Price(TUESDAY, OPEN, open, "KRW", basis)),
                service.compare(SYMBOL, PUBLISHED, AS_OF, basis));

        var order = inOrder(provider, client);
        order.verify(provider).forCurrentUser(SYMBOL, KRX);
        order.verify(client).calendar();
        order.verify(client).history(DAILY, basis, FRIDAY, TUESDAY);
        verifyNoMoreInteractions(provider, client);
    }

    @Test void utcAndSeoulAreTheSameInstantAndEachCallRequiresAuthorization() {
        when(client.history(DAILY, ORIGINAL, FRIDAY, TUESDAY))
                .thenReturn(history(ORIGINAL, AS_OF.withOffsetSameInstant(ZoneOffset.UTC), FRIDAY_BAR, TUESDAY_BAR));

        var seoul = service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL);
        var utc = service.compare(SYMBOL, PUBLISHED.withOffsetSameInstant(ZoneOffset.UTC),
                AS_OF.withOffsetSameInstant(ZoneOffset.UTC), ORIGINAL);

        assertInstanceOf(Comparison.class, seoul);
        assertEquals(seoul, utc);
        verify(provider, times(2)).forCurrentUser(SYMBOL, KRX);
        verify(client, times(2)).calendar();
        verify(client, times(2)).history(DAILY, ORIGINAL, FRIDAY, TUESDAY);
    }

    @Test void receiptDateOnlyOrUnconfirmedSymbolNeverStartsAQuoteLookup() {
        // 공통 dart_original 예시의 receipt_date=2026-12-28, published_at=null.
        assertEquals(PUBLICATION_TIME_UNKNOWN, service.compare(SYMBOL, null,
                OffsetDateTime.parse("2026-12-30T00:03:00Z"), ORIGINAL));
        assertEquals(SYMBOL_UNCONFIRMED, service.compare(null, PUBLISHED, AS_OF, ORIGINAL));
        assertEquals(SYMBOL_UNCONFIRMED, service.compare("00000001", PUBLISHED, AS_OF, ORIGINAL));
        assertEquals(INVALID_REQUEST, service.compare(SYMBOL, PUBLISHED, AS_OF, null));
        assertEquals(AFTER_CUTOFF, service.compare(SYMBOL, PUBLISHED, PUBLISHED.minusNanos(1), ORIGINAL));
        verifyNoInteractions(provider, client);
    }

    @Test void waitsForTheConfirmedDelayedOpenWithoutRequestingFutureBars() {
        assertEquals(PRICE_PENDING, service.compare(SYMBOL, PUBLISHED, OPEN_AT.minusNanos(1), ORIGINAL));
        verify(client).calendar();
        verifyNoMoreInteractions(client);
    }

    @Test void todaysTuesdayCalendarCannotProveWhatHappenedOnFriday() {
        when(client.calendar()).thenReturn(new MarketCalendar(KRX, TUESDAY, true,
                TUESDAY.plusDays(1), null, AS_OF));

        assertEquals(TRADING_DAY_UNKNOWN, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
        verify(client).calendar();
        verifyNoMoreInteractions(client);
    }

    @Test void onlyAnExplicitClosureIsAHolidayEvenWhenUtcDateIsSunday() {
        var monday = OffsetDateTime.parse("2026-10-18T23:30:00Z");
        when(client.calendar()).thenReturn(
                new MarketCalendar(KRX, MONDAY, false, TUESDAY, OPEN_AT, monday),
                new MarketCalendar(KRX, MONDAY, null, TUESDAY, null, monday));

        assertEquals(MARKET_CLOSED, service.compare(SYMBOL, monday, AS_OF, ORIGINAL));
        assertEquals(TRADING_DAY_UNKNOWN, service.compare(SYMBOL, monday, AS_OF, ORIGINAL));
        verify(client, times(2)).calendar();
        verifyNoMoreInteractions(client);
    }

    static List<Arguments> incompleteSchedules() {
        return List.of(
                arguments(null, null, TRADING_DAY_UNKNOWN),
                arguments(FRIDAY, OPEN_AT, TRADING_DAY_UNKNOWN),
                arguments(TUESDAY, null, SESSION_TIME_UNKNOWN),
                arguments(TUESDAY, OPEN_AT.minusDays(1), SESSION_TIME_UNKNOWN),
                arguments(TUESDAY, OPEN_AT.minusHours(1), SESSION_TIME_UNKNOWN));
    }

    @ParameterizedTest
    @MethodSource("incompleteSchedules")
    void requiresConsistentNextDayAndOpeningTime(LocalDate next, OffsetDateTime opensAt, Deferred expected) {
        when(client.calendar()).thenReturn(new MarketCalendar(KRX, FRIDAY, true, next, opensAt, PUBLISHED));

        assertEquals(expected, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
        verify(client).calendar();
        verifyNoMoreInteractions(client);
    }

    static List<History> missingPrices() {
        var noOpen = new Candle(TUESDAY, 0, 10600, 10400, 10450, 70);
        var noTrades = new Candle(FRIDAY, 9700, 10300, 9600, 10000, 0);
        return List.of(
                history(ORIGINAL, AS_OF),
                history(ORIGINAL, AS_OF, FRIDAY_BAR),
                history(ORIGINAL, AS_OF, TUESDAY_BAR),
                history(ORIGINAL, AS_OF, FRIDAY_BAR, noOpen),
                history(ORIGINAL, AS_OF, noTrades, TUESDAY_BAR));
    }

    @ParameterizedTest
    @MethodSource("missingPrices")
    void missingOrUntradedBarsOnConfirmedDaysAreNotHolidays(History response) {
        when(client.history(DAILY, ORIGINAL, FRIDAY, TUESDAY)).thenReturn(response);
        assertEquals(PRICE_MISSING, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
    }

    @ParameterizedTest
    @EnumSource(Basis.class)
    void neverMixesRequestedAndReturnedBasis(Basis basis) {
        var other = basis == ORIGINAL ? ADJUSTED : ORIGINAL;
        when(client.history(DAILY, basis, FRIDAY, TUESDAY))
                .thenReturn(history(other, AS_OF, FRIDAY_BAR, TUESDAY_BAR));
        assertEquals(BASIS_MISMATCH, service.compare(SYMBOL, PUBLISHED, AS_OF, basis));
    }

    static List<History> inconsistentHistories() {
        var bars = List.of(FRIDAY_BAR, TUESDAY_BAR);
        var monday = new Candle(MONDAY, 9000, 9000, 9000, 9000, 10);
        var future = new Candle(TUESDAY.plusDays(1), 9000, 9000, 9000, 9000, 10);
        return List.of(
                history(ORIGINAL, AS_OF, FRIDAY_BAR, monday, TUESDAY_BAR),
                history(ORIGINAL, AS_OF, FRIDAY_BAR, TUESDAY_BAR, future),
                history(ORIGINAL, AS_OF, FRIDAY_BAR, FRIDAY_BAR, TUESDAY_BAR),
                new History("000002", KRX, DAILY, ORIGINAL, FRIDAY, TUESDAY, bars, AS_OF),
                new History(SYMBOL, NXT, DAILY, ORIGINAL, FRIDAY, TUESDAY, bars, AS_OF),
                new History(SYMBOL, KRX, WEEKLY, ORIGINAL, FRIDAY, TUESDAY, bars, AS_OF),
                new History(SYMBOL, KRX, DAILY, ORIGINAL, MONDAY, TUESDAY, bars, AS_OF));
    }

    @ParameterizedTest
    @MethodSource("inconsistentHistories")
    void rejectsHistoryThatContradictsTheRequestOrSchedule(History response) {
        when(client.history(DAILY, ORIGINAL, FRIDAY, TUESDAY)).thenReturn(response);
        assertEquals(INCONSISTENT_HISTORY, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
    }

    @Test void rejectsObservationsAfterCutoffOrBeforeTheOpeningPriceCouldExist() {
        when(client.history(DAILY, ORIGINAL, FRIDAY, TUESDAY)).thenReturn(
                history(ORIGINAL, OPEN_AT.minusNanos(1), FRIDAY_BAR, TUESDAY_BAR),
                history(ORIGINAL, AS_OF.plusNanos(1), FRIDAY_BAR, TUESDAY_BAR));

        assertEquals(PRICE_PENDING, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
        assertEquals(AFTER_CUTOFF, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));

        when(client.calendar()).thenReturn(new MarketCalendar(KRX, FRIDAY, false, TUESDAY, OPEN_AT,
                PUBLISHED.plusSeconds(1)));
        assertEquals(AFTER_CUTOFF, service.compare(SYMBOL, PUBLISHED, PUBLISHED, ORIGINAL));
        verify(client, times(2)).history(DAILY, ORIGINAL, FRIDAY, TUESDAY);
    }

    @Test void intradayUsesOnlyThePublicationDayOnceItsCloseIsObservable() {
        var news = PUBLISHED.withHour(12);
        var close = PUBLISHED.withHour(15);
        when(client.history(DAILY, ORIGINAL, FRIDAY, FRIDAY)).thenReturn(
                new History(SYMBOL, KRX, DAILY, ORIGINAL, FRIDAY, FRIDAY, List.of(FRIDAY_BAR), close));

        assertEquals(PRICE_PENDING, service.compare(SYMBOL, news, close.minusNanos(1), ORIGINAL));
        assertEquals(new Comparison(
                new Price(FRIDAY, OPEN, 9700, "KRW", ORIGINAL),
                new Price(FRIDAY, CLOSE, 10000, "KRW", ORIGINAL)),
                service.compare(SYMBOL, news, close, ORIGINAL));
        verify(client).history(DAILY, ORIGINAL, FRIDAY, FRIDAY);
    }

    @Test void cannotInferPreviousTradingDaySessionHoursOrOrderingAtTheBoundary() {
        var beforeOpenUtc = OffsetDateTime.parse("2026-10-15T23:30:00Z");
        assertEquals(TRADING_DAY_UNKNOWN, service.compare(SYMBOL, beforeOpenUtc, AS_OF, ORIGINAL));
        assertEquals(PRICE_ORDER_UNKNOWN, service.compare(SYMBOL, PUBLISHED.withHour(9).withMinute(0), AS_OF, ORIGINAL));
        assertEquals(PRICE_ORDER_UNKNOWN, service.compare(SYMBOL, PUBLISHED.withHour(15), AS_OF, ORIGINAL));
        var noHours = new PublicationQuoteService(Optional.of(provider), Optional.empty());
        assertEquals(SESSION_TIME_UNKNOWN, noHours.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
        verify(client, times(4)).calendar();
        verifyNoMoreInteractions(client);
    }

    @Test void missingLoginConsentAndFeedNeverFallbackToAnotherSource() {
        when(provider.forCurrentUser(SYMBOL, KRX))
                .thenThrow(new ResponseStatusException(UNAUTHORIZED))
                .thenThrow(new AccessDenied(AccessDenied.Reason.CONSENT_REQUIRED))
                .thenReturn(Optional.empty());

        assertEquals(LOGIN_REQUIRED, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
        assertEquals(ACCESS_DENIED, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
        assertEquals(QUOTES_UNAVAILABLE, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
        verifyNoInteractions(client);
    }

    @Test void springWiresTheAvailableMarketBeansWithoutRequiringALiveFeed() {
        var context = new ApplicationContextRunner().withUserConfiguration(PublicationQuoteService.class);
        context.run(app -> assertEquals(QUOTES_UNAVAILABLE, app.getBean(PublicationQuoteService.class)
                .compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL)));

        when(client.history(DAILY, ORIGINAL, FRIDAY, TUESDAY))
                .thenReturn(history(ORIGINAL, AS_OF, FRIDAY_BAR, TUESDAY_BAR));
        context.withBean(QuoteClientProvider.class, () -> provider)
                .withBean(KrxSessions.class, () -> sessions)
                .run(app -> assertInstanceOf(Comparison.class, app.getBean(PublicationQuoteService.class)
                        .compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL)));
        verify(provider).forCurrentUser(SYMBOL, KRX);
    }

    @Test void calendarAndHistoryFailuresAreNotClosuresOrMissingBars() {
        when(client.history(DAILY, ORIGINAL, FRIDAY, TUESDAY))
                .thenThrow(new ResponseStatusException(FORBIDDEN))
                .thenThrow(new IllegalStateException());

        assertEquals(ACCESS_DENIED, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
        assertEquals(QUOTES_UNAVAILABLE, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));

        // 현재가 전용 Client의 기본 calendar()는 503을 던진다.
        when(client.calendar()).thenCallRealMethod();
        assertEquals(QUOTES_UNAVAILABLE, service.compare(SYMBOL, PUBLISHED, AS_OF, ORIGINAL));
        verify(client, times(2)).history(DAILY, ORIGINAL, FRIDAY, TUESDAY);
    }
}
