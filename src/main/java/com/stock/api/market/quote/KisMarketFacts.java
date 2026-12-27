package com.stock.api.market.quote;

import com.stock.api.market.model.MarketKey.Venue;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;

import static com.stock.api.market.quote.QuoteController.*;
import static java.time.format.DateTimeFormatter.BASIC_ISO_DATE;

final class KisMarketFacts {
    private static final DateTimeFormatter CLOCK =
            DateTimeFormatter.ofPattern("HHmmss").withResolverStyle(ResolverStyle.STRICT);

    private KisMarketFacts() {}

    private static Long shares(JsonNode row, String field) {
        var value = row.path(field).asString("").strip();
        return value.isEmpty() ? null : Long.valueOf(value);
    }

    private record Daily(Long individual, Long foreign, Long institutional) {}

    static InvestorFlow investors(JsonNode rows, String symbol, Venue venue, OffsetDateTime fetchedAt) {
        if (!rows.isArray()) throw new IllegalArgumentException("Expected investor rows");
        var days = new TreeMap<LocalDate, Daily>(Comparator.reverseOrder());
        for (var row : rows) {
            if (row.isObject() && row.isEmpty()) continue;
            if (row.has("stck_shrn_iscd") && !symbol.equals(row.get("stck_shrn_iscd").asString("")))
                throw new IllegalArgumentException("Unexpected investor symbol");
            var day = LocalDate.parse(row.path("stck_bsop_date").asString(""), BASIC_ISO_DATE);
            if (day.isAfter(fetchedAt.toLocalDate())) throw new IllegalArgumentException("Future investor data");
            var value = new Daily(shares(row, "prsn_ntby_qty"), shares(row, "frgn_ntby_qty"),
                    shares(row, "orgn_ntby_qty"));
            var prior = days.putIfAbsent(day, value);
            if (prior != null && !prior.equals(value)) throw new IllegalArgumentException("Conflicting investor data");
        }
        if (days.isEmpty()) return null;
        var latest = List.copyOf(days.values());
        return new InvestorFlow(symbol, venue, days.firstKey(), fetchedAt,
                sum(latest, 1), sum(latest, 5), sum(latest, 20));
    }

    // Never turn an incomplete observation into zero or substitute an older session.
    private static NetShares sum(List<Daily> rows, int count) {
        if (rows.size() < count) return null;
        long individuals = 0, foreigners = 0, institutions = 0;
        for (var day : rows.subList(0, count)) {
            if (day.individual == null || day.foreign == null || day.institutional == null) return null;
            individuals = Math.addExact(individuals, day.individual);
            foreigners = Math.addExact(foreigners, day.foreign);
            institutions = Math.addExact(institutions, day.institutional);
        }
        return new NetShares(individuals, foreigners, institutions);
    }

    private static OffsetTime time(String value) {
        return LocalTime.parse(value, CLOCK).atOffset(ZoneOffset.ofHours(9));
    }

    static ViStatus vi(JsonNode rows, String symbol, LocalDate date, OffsetDateTime fetchedAt) {
        if (!rows.isArray() || !date.equals(fetchedAt.toLocalDate()))
            throw new IllegalArgumentException("Invalid VI snapshot");
        var latest = new ViStatus(symbol, Venue.KRX, date, fetchedAt, null, null, null);
        for (var row : rows) {
            if (row.isObject() && row.isEmpty()) continue;
            if (!symbol.equals(row.path("mksc_shrn_iscd").asString(""))
                    || !date.format(BASIC_ISO_DATE).equals(row.path("bsop_date").asString("")))
                throw new IllegalArgumentException("VI snapshot mismatch");
            var start = time(row.path("cntg_vi_hour").asString(""));
            String end = row.path("vi_cncl_hour").asString("").strip();
            var release = end.isEmpty() || end.equals("000000") ? null : time(end);
            if (start.isAfter(fetchedAt.toOffsetTime()) || release != null &&
                    (release.isBefore(start) || release.isAfter(fetchedAt.toOffsetTime())))
                throw new IllegalArgumentException("Invalid VI event time");
            String code = row.path("vi_cls_code").asString("").strip();
            Boolean active = null;
            if (code.equals("Y") && release == null) active = true;
            if (code.equals("N") && release != null) active = false;
            var event = new ViStatus(symbol, Venue.KRX, date, fetchedAt, active, start, release);
            if (latest.triggeredAt() == null || latest.triggeredAt().isBefore(start)) latest = event;
            else if (start.equals(latest.triggeredAt()) && !latest.equals(event))
                throw new IllegalArgumentException("Conflicting VI events");
        }
        return latest;
    }
}
