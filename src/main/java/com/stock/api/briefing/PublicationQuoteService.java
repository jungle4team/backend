package com.stock.api.briefing;

import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.market.quote.QuoteClientProvider;
import com.stock.api.market.quote.QuoteController.Basis;
import com.stock.api.market.quote.QuoteController.Candle;
import com.stock.api.market.quote.QuoteController.History;
import com.stock.api.market.quote.QuoteController.MarketCalendar;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.market.model.MarketKey.Venue.KRX;
import static com.stock.api.market.quote.QuoteController.Period.DAILY;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@Service
final class PublicationQuoteService {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    sealed interface Result {}

    enum Deferred implements Result {
        SYMBOL_UNCONFIRMED, PUBLICATION_TIME_UNKNOWN, INVALID_REQUEST, AFTER_CUTOFF,
        LOGIN_REQUIRED, ACCESS_DENIED, QUOTES_UNAVAILABLE,
        TRADING_DAY_UNKNOWN, MARKET_CLOSED, SESSION_TIME_UNKNOWN, PRICE_ORDER_UNKNOWN,
        PRICE_PENDING, PRICE_MISSING, BASIS_MISMATCH, INCONSISTENT_HISTORY
    }

    enum PriceType { OPEN, CLOSE }

    record Price(LocalDate tradingDay, PriceType type, long amount, String unit, Basis basis) {
        private static Price of(Candle bar, PriceType type, Basis basis) {
            long amount = type == PriceType.OPEN ? bar.open() : bar.close();
            return new Price(bar.tradingDay(), type, amount, "KRW", basis);
        }
    }

    record Comparison(Price before, Price after) implements Result {}

    private final Optional<QuoteClientProvider> provider;
    private final Optional<KrxSessions> sessions;
    private final Clock clock;

    @Autowired
    PublicationQuoteService(Optional<QuoteClientProvider> provider, Optional<KrxSessions> sessions) {
        this(provider, sessions, Clock.systemUTC());
    }

    PublicationQuoteService(Optional<QuoteClientProvider> provider, Optional<KrxSessions> sessions, Clock clock) {
        this.provider = provider;
        this.sessions = sessions;
        this.clock = clock;
    }

    /**
     * 종목 대조가 끝난 코드와 원문의 published_at만 받는다.
     * 장중 발표는 당일 시가·종가, 장후 발표는 당일 종가·다음 거래일 시가로 비교한다.
     *
     * <p>지금 시세 제공자의 calendar()는 조회한 날의 일정만 알려 준다. 그래서 장후 발표는 아직 Comparison이
     * 되지 않는다. 당일에는 다음 시가가 없어 보류하고, 다음 날부터는 TRADING_DAY_UNKNOWN이다.
     * 날짜를 지정하는 거래일 조회가 생기면 이 경로를 연결한다.
     */
    Result compareNow(String confirmedSymbol, OffsetDateTime publishedAt, Basis basis) {
        // 호출 시각이 기준 시각이다. 조회가 그보다 늦게 끝나는 것은 보류 사유가 아니다.
        return compare(confirmedSymbol, publishedAt, OffsetDateTime.now(clock), OffsetDateTime.MAX, basis);
    }

    /**
     * 지정한 기준 시각으로 비교한다. 시세 조회도 asOf 전에 끝나야 하므로 현재 시각을 그대로 넘기면
     * AFTER_CUTOFF가 된다. 지금 기준이면 {@link #compareNow}를 쓴다.
     */
    Result compare(String confirmedSymbol, OffsetDateTime publishedAt, OffsetDateTime asOf, Basis basis) {
        return compare(confirmedSymbol, publishedAt, asOf, asOf, basis);
    }

    private Result compare(String confirmedSymbol, OffsetDateTime publishedAt, OffsetDateTime asOf,
            OffsetDateTime fetchDeadline, Basis basis) {
        if (publishedAt == null) return Deferred.PUBLICATION_TIME_UNKNOWN;
        if (!StockSymbol.valid(confirmedSymbol)) return Deferred.SYMBOL_UNCONFIRMED;
        if (asOf == null || basis == null) return Deferred.INVALID_REQUEST;
        if (publishedAt.isAfter(asOf)) return Deferred.AFTER_CUTOFF;

        QuoteClientProvider.Client client;
        MarketCalendar calendar;
        try {
            client = provider.flatMap(p -> p.forCurrentUser(confirmedSymbol, KRX)).orElse(null);
            if (client == null) return Deferred.QUOTES_UNAVAILABLE;
            calendar = client.calendar();
        } catch (RuntimeException failure) {
            return quoteFailure(failure);
        }

        var published = publishedAt.atZoneSameInstant(SEOUL);
        var day = published.toLocalDate();
        if (calendar == null) return Deferred.QUOTES_UNAVAILABLE;
        // calendar()의 개장 여부는 응답 날짜에만 유효하다. 시간표만으로 거래일을 판정하지 않는다.
        if (calendar.venue() != KRX || !day.equals(calendar.date()) || calendar.openDay() == null
                || calendar.fetchedAt() == null) return Deferred.TRADING_DAY_UNKNOWN;
        if (calendar.fetchedAt().isAfter(fetchDeadline)) return Deferred.AFTER_CUTOFF;
        if (!calendar.openDay()) return Deferred.MARKET_CLOSED;

        var hours = hoursOn(day);
        if (hours == null) return Deferred.SESSION_TIME_UNKNOWN;
        var time = published.toLocalTime();
        // 장전 발표에는 직전 거래일이 필요하지만 오늘 기준 달력에는 그 정보가 없다.
        if (time.isBefore(hours.open())) return Deferred.TRADING_DAY_UNKNOWN;
        if (time.equals(hours.open()) || time.equals(hours.close())) return Deferred.PRICE_ORDER_UNKNOWN;

        LocalDate to;
        OffsetDateTime availableAt;
        if (time.isBefore(hours.close())) {
            to = day;
            availableAt = day.atTime(hours.close()).atZone(SEOUL).toOffsetDateTime();
        } else {
            to = calendar.nextTradingDay();
            if (to == null || !to.isAfter(day)) return Deferred.TRADING_DAY_UNKNOWN;
            availableAt = calendar.nextRegularOpenAt();
            if (!confirmedOpen(to, availableAt)) return Deferred.SESSION_TIME_UNKNOWN;
        }
        if (asOf.isBefore(availableAt)) return Deferred.PRICE_PENDING;

        History history;
        try {
            history = client.history(DAILY, basis, day, to);
        } catch (RuntimeException failure) {
            return quoteFailure(failure);
        }
        if (history == null || history.fetchedAt() == null || history.candles() == null)
            return Deferred.QUOTES_UNAVAILABLE;
        if (history.fetchedAt().isAfter(fetchDeadline)) return Deferred.AFTER_CUTOFF;
        // 조회 완료 시각은 체결 시각이 아니다. 개장·마감 전 응답으로 이후 가격을 확정하지 않는다.
        if (history.fetchedAt().isBefore(availableAt)) return Deferred.PRICE_PENDING;
        if (history.basis() != basis) return Deferred.BASIS_MISMATCH;
        if (!confirmedSymbol.equals(history.symbol()) || history.venue() != KRX || history.period() != DAILY
                || !day.equals(history.from()) || !to.equals(history.to())) return Deferred.INCONSISTENT_HISTORY;
        return select(history);
    }

    private KrxSessions.Hours hoursOn(LocalDate day) {
        return sessions.map(s -> s.sessions().get(day)).orElse(null);
    }

    private boolean confirmedOpen(LocalDate day, OffsetDateTime opensAt) {
        if (opensAt == null) return false;
        var open = opensAt.atZoneSameInstant(SEOUL);
        var hours = hoursOn(day);
        return day.equals(open.toLocalDate()) && (hours == null || hours.open().equals(open.toLocalTime()));
    }

    private static Result select(History history) {
        var from = history.from();
        var to = history.to();
        var bars = new HashMap<LocalDate, Candle>();
        for (var bar : history.candles()) {
            // 연속한 두 거래일 사이에 다른 봉이 있거나 조회 범위를 벗어나면 비교할 수 없다.
            if (bar == null || (!from.equals(bar.tradingDay()) && !to.equals(bar.tradingDay())))
                return Deferred.INCONSISTENT_HISTORY;
            if (bars.putIfAbsent(bar.tradingDay(), bar) != null) return Deferred.INCONSISTENT_HISTORY;
        }
        var first = bars.get(from);
        var last = bars.get(to);
        if (first == null || last == null || first.volume() <= 0 || last.volume() <= 0)
            return Deferred.PRICE_MISSING;

        boolean intraday = from.equals(to);
        var before = Price.of(first, intraday ? PriceType.OPEN : PriceType.CLOSE, history.basis());
        var after = Price.of(last, intraday ? PriceType.CLOSE : PriceType.OPEN, history.basis());
        if (before.amount() <= 0 || after.amount() <= 0) return Deferred.PRICE_MISSING;
        return new Comparison(before, after);
    }

    private static Deferred quoteFailure(RuntimeException failure) {
        if (failure instanceof ResponseStatusException response) {
            if (response.getStatusCode().isSameCodeAs(UNAUTHORIZED)) return Deferred.LOGIN_REQUIRED;
            if (response.getStatusCode().isSameCodeAs(FORBIDDEN)) return Deferred.ACCESS_DENIED;
        }
        if (failure instanceof SecurityException) return Deferred.ACCESS_DENIED;
        return Deferred.QUOTES_UNAVAILABLE;
    }
}
