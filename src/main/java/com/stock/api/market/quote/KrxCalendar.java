package com.stock.api.market.quote;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.quote.QuoteController.MarketCalendar;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

import static java.time.format.DateTimeFormatter.BASIC_ISO_DATE;

/** Only exchange dates are shared. The account-bound loader is never retained. */
final class KrxCalendar {
    // 미확인 응답은 다음 5분 주기 장마감 작업 전에 만료한다.
    private static final int UNKNOWN_DAY_CACHE_MINUTES = 4;
    private final Map<LocalDate, LocalTime> regularStarts;
    private MarketCalendar cached;

    KrxCalendar(Map<LocalDate, LocalTime> regularStarts) {
        this.regularStarts = Map.copyOf(regularStarts);
    }

    synchronized MarketCalendar lookup(OffsetDateTime now, Function<LocalDate, JsonNode> load) {
        var date = now.toLocalDate();
        if (cached == null || !cached.date().equals(date)
                || (cached.openDay() == null && !now.isBefore(cached.fetchedAt().plusMinutes(UNKNOWN_DAY_CACHE_MINUTES)))) {
            var rows = load.apply(date);
            if (!rows.isArray()) throw new IllegalArgumentException("Expected calendar rows");
            var days = new HashMap<LocalDate, Boolean>();
            for (var row : rows) {
                if (row.isObject() && row.isEmpty()) continue;
                var day = LocalDate.parse(row.path("bass_dt").asString(""), BASIC_ISO_DATE);
                var code = row.path("opnd_yn").asString("");
                if (!code.equals("Y") && !code.equals("N")) continue;
                var open = code.equals("Y");
                var old = days.putIfAbsent(day, open);
                if (old != null && old != open) throw new IllegalArgumentException("Conflicting calendar");
            }
            LocalDate next = null;
            for (var day = date.plusDays(1); days.containsKey(day); day = day.plusDays(1)) {
                if (days.get(day)) {
                    next = day;
                    break;
                }
            }
            cached = new MarketCalendar(Venue.KRX, date, days.get(date), next, null, now);
        }
        // A delayed opening cannot be inferred from opnd_yn. Use confirmed times only.
        OffsetDateTime nextOpen = null;
        var today = regularStarts.get(date);
        if (Boolean.TRUE.equals(cached.openDay()) && today != null && now.toLocalTime().isBefore(today))
            nextOpen = now.with(today);
        else if (cached.nextTradingDay() != null &&
                (Boolean.FALSE.equals(cached.openDay()) || Boolean.TRUE.equals(cached.openDay()) && today != null)) {
            var time = regularStarts.get(cached.nextTradingDay());
            if (time != null) nextOpen = cached.nextTradingDay().atTime(time).atOffset(ZoneOffset.ofHours(9));
        }
        return new MarketCalendar(Venue.KRX, date, cached.openDay(), cached.nextTradingDay(),
                nextOpen, cached.fetchedAt());
    }
}
