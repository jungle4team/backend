package com.stock.api.market.quote;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.MarketPhase;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.temporal.TemporalAdjusters;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;

import static com.stock.api.market.quote.QuoteController.*;
import static java.time.format.DateTimeFormatter.BASIC_ISO_DATE;

public record KisQuotes(Transport client, String symbol, Venue venue, KrxCalendar exchangeCalendar, Clock clock)
        implements QuoteClientProvider.Client {
    private static final KrxCalendar SHARED_CALENDAR = new KrxCalendar(Map.of());

    KisQuotes(Transport client, String symbol, Venue venue) {
        this(client, symbol, venue, SHARED_CALENDAR);
    }

    KisQuotes(Transport client, String symbol, Venue venue, KrxCalendar calendar) {
        this(client, symbol, venue, calendar, Clock.systemUTC());
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneId.of("Asia/Seoul"));
    }

    interface Transport {
        JsonNode get(Endpoint endpoint, Map<String, String> query);
    }

    public enum Endpoint {
        PRICE("inquire-price", "FHKST01010100"),
        SESSION("inquire-asking-price-exp-ccn", "FHKST01010200"),
        HISTORY("inquire-daily-itemchartprice", "FHKST03010100"),
        INVESTOR("inquire-investor", "FHKST01010900"),
        VI("inquire-vi-status", "FHPST01390000"),
        HOLIDAY("chk-holiday", "CTCA0903R");

        private final String path;
        private final String trId;

        Endpoint(String name, String trId) {
            this.path = "/uapi/domestic-stock/v1/quotations/" + name;
            this.trId = trId;
        }

        public String path() { return path; }
        public String trId() { return trId; }
    }

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("HHmmss").withResolverStyle(ResolverStyle.STRICT);

    private JsonNode get(Endpoint endpoint, Map<String, String> params) {
        var query = new HashMap<>(params);
        query.put("FID_INPUT_ISCD", symbol);
        query.put("FID_COND_MRKT_DIV_CODE", switch (venue) {
            case KRX -> "J";
            case NXT -> "NX";
            case INTEGRATED -> "UN";
        });
        return request(endpoint, Map.copyOf(query));
    }

    private JsonNode request(Endpoint endpoint, Map<String, String> query) {
        return checked(client.get(endpoint, query));
    }

    private static JsonNode checked(JsonNode response) {
        if (!"0".equals(response.path("rt_cd").asString(""))) {
            throw new IllegalStateException("KIS rejected quote");
        }
        return response;
    }

    private void verifySymbol(JsonNode row) {
        if (!symbol.equals(row.path("stck_shrn_iscd").asString(""))) {
            throw new IllegalArgumentException("Unexpected symbol");
        }
    }

    private static long number(JsonNode row, String field) {
        String value = row.path(field).asString("");
        if (!value.matches("[0-9]+")) throw new IllegalArgumentException(field);
        return Long.parseLong(value);
    }

    private static LocalDate day(JsonNode row) {
        return parseDate(row.path("stck_bsop_date").asString(""));
    }

    private static LocalDate parseDate(String date) {
        if (date.isBlank()) return null;
        if (!date.matches("[0-9]{8}")) throw new IllegalArgumentException("Invalid date");
        return LocalDate.parse(date, BASIC_ISO_DATE);
    }

    private static Long positiveOrNull(JsonNode row, String field) {
        if (row.path(field).asString("").isBlank()) return null;
        long value = number(row, field);
        return value == 0 ? null : value;
    }

    private static LocalDate week52Date(JsonNode row, String field) {
        String date = row.path(field).asString("");
        return date.equals("00000000") ? null : parseDate(date);
    }

    private static BigDecimal percentage(JsonNode row, String field) {
        String value = row.path(field).asString("");
        if (value.isBlank()) return null;
        if (!value.matches("[+-]?[0-9]+([.][0-9]+)?")) throw new IllegalArgumentException(field);
        return new BigDecimal(value);
    }

    private static Boolean yesNo(JsonNode row, String field) {
        return switch (row.path(field).asString("").strip()) {
            case "Y" -> true;
            case "N" -> false;
            default -> null;
        };
    }

    private static MarketWarning warning(JsonNode row) {
        return switch (row.path("mrkt_warn_cls_code").asString("").strip()) {
            case "00" -> MarketWarning.NONE;
            case "01" -> MarketWarning.CAUTION;
            case "02" -> MarketWarning.WARNING;
            case "03" -> MarketWarning.RISK;
            default -> MarketWarning.UNKNOWN;
        };
    }

    @Override public Price price() {
        return price(get(Endpoint.PRICE, Map.of()).required("output"));
    }

    @Override public QuoteClientProvider.ScreeningQuote screeningQuote() {
        var row = get(Endpoint.PRICE, Map.of()).required("output");
        var price = price(row);
        if (price == null) return null;
        Long value = row.path("acml_tr_pbmn").asString("").isBlank() ? null : number(row, "acml_tr_pbmn");
        String time = row.path("stck_cntg_hour").asString("");
        var asOf = price.tradingDay() == null || time.isBlank() || time.equals("000000") ? null
                : price.tradingDay().atTime(LocalTime.parse(time, TIME)).toInstant(ZoneOffset.ofHours(9));
        return new QuoteClientProvider.ScreeningQuote(price, value, asOf);
    }

    private Price price(JsonNode row) {
        if (row.isObject() && row.isEmpty()) return null;
        verifySymbol(row);
        long price = number(row, "stck_prpr");
        if (price == 0) return null;
        var cap = positiveOrNull(row, "hts_avls");
        String industry = row.path("bstp_kor_isnm").asString("").strip();
        return new Price(symbol, venue, Basis.ORIGINAL, day(row), price,
                number(row, "stck_oprc"), number(row, "stck_hgpr"), number(row, "stck_lwpr"),
                number(row, "acml_vol"), now(),
                positiveOrNull(row, "w52_hgpr"), week52Date(row, "w52_hgpr_date"),
                percentage(row, "w52_hgpr_vrss_prpr_ctrt"),
                positiveOrNull(row, "w52_lwpr"), week52Date(row, "w52_lwpr_date"),
                percentage(row, "w52_lwpr_vrss_prpr_ctrt"),
                percentage(row, "prdy_ctrt"), cap == null ? null : Math.multiplyExact(cap, 100_000_000L),
                positiveOrNull(row, "stck_mxpr"), positiveOrNull(row, "stck_llam"),
                yesNo(row, "temp_stop_yn"), yesNo(row, "mang_issu_cls_code"), warning(row),
                industry.isEmpty() ? null : industry);
    }

    @Override public Session session() {
        var response = get(Endpoint.SESSION, Map.of());
        var book = response.required("output1");
        var trade = response.required("output2");
        if (!book.isObject() || !trade.isObject()) throw new IllegalArgumentException("Invalid book");
        if (book.isEmpty() && trade.isEmpty()) return null;
        verifySymbol(trade);
        String code = book.required("new_mkop_cls_code").asString("");
        var phase = switch (code) {
            case "10" -> MarketPhase.PRE_OPEN;
            case "20" -> MarketPhase.REGULAR;
            case "21" -> MarketPhase.CLOSING;
            case "30", "31", "40" -> MarketPhase.AFTER_HOURS;
            case "49" -> MarketPhase.AFTER_HOURS_INDICATIVE;
            default -> MarketPhase.UNKNOWN;
        };
        String time = book.required("aspr_acpt_hour").asString("");
        return new Session(symbol, venue, day(trade), phase, code,
                time.isBlank() ? null : LocalTime.parse(time, TIME).atOffset(ZoneOffset.ofHours(9)), now());
    }

    @Override public InvestorFlow investorFlow() {
        if (venue == Venue.INTEGRATED) throw new IllegalArgumentException("Unsupported investor market");
        var rows = get(Endpoint.INVESTOR, Map.of()).required("output");
        return KisMarketFacts.investors(rows, symbol, venue, now());
    }

    @Override public ViStatus viStatus() {
        if (venue != Venue.KRX) throw new IllegalArgumentException("Unsupported VI market");
        var date = now().toLocalDate();
        var rows = request(Endpoint.VI, Map.of("FID_DIV_CLS_CODE", "0", "FID_COND_SCR_DIV_CODE", "20139",
                "FID_MRKT_CLS_CODE", "0", "FID_INPUT_ISCD", symbol, "FID_RANK_SORT_CLS_CODE", "0",
                "FID_INPUT_DATE_1", date.format(BASIC_ISO_DATE), "FID_TRGT_CLS_CODE", "",
                "FID_TRGT_EXLS_CLS_CODE", "")).required("output");
        return KisMarketFacts.vi(rows, symbol, date, now());
    }

    @Override public MarketCalendar calendar() {
        if (venue != Venue.KRX) throw new IllegalArgumentException("Unsupported calendar market");
        return calendar(client, exchangeCalendar, now());
    }

    static MarketCalendar calendar(Transport client, KrxCalendar calendar, OffsetDateTime now) {
        return calendar.lookup(now, date -> checked(client.get(Endpoint.HOLIDAY,
                Map.of("BASS_DT", date.format(BASIC_ISO_DATE), "CTX_AREA_FK", "", "CTX_AREA_NK", "")))
                .required("output"));
    }

    @Override public History history(Period period, Basis basis, LocalDate from, LocalDate to) {
        var candles = new TreeMap<LocalDate, Candle>();
        // KIS caps each response at 100 bars. Keep weekly and monthly page boundaries aligned.
        for (var start = from; !start.isAfter(to); ) {
            var end = switch (period) {
                case DAILY -> start.plusDays(99);
                case WEEKLY -> start.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY)).plusWeeks(99);
                case MONTHLY -> start.plusMonths(99).with(TemporalAdjusters.lastDayOfMonth());
            };
            if (end.isAfter(to)) end = to;
            var response = get(Endpoint.HISTORY, Map.of(
                    "FID_INPUT_DATE_1", start.format(BASIC_ISO_DATE),
                    "FID_INPUT_DATE_2", end.format(BASIC_ISO_DATE),
                    "FID_PERIOD_DIV_CODE", switch (period) {
                        case DAILY -> "D";
                        case WEEKLY -> "W";
                        case MONTHLY -> "M";
                    },
                    "FID_ORG_ADJ_PRC", basis == Basis.ADJUSTED ? "0" : "1"));
            var header = response.path("output1");
            if (header.has("stck_shrn_iscd")) verifySymbol(header);
            var rows = response.required("output2");
            if (!rows.isArray()) throw new IllegalArgumentException("Invalid candles");
            for (var row : rows) {
                if (row.isObject() && row.isEmpty()) continue;
                if (row.has("stck_shrn_iscd")) verifySymbol(row);
                var date = day(row);
                if (date == null) throw new IllegalArgumentException("Missing trading day");
                if (date.isBefore(start) || date.isAfter(end)) continue;
                var candle = new Candle(date, number(row, "stck_oprc"), number(row, "stck_hgpr"),
                        number(row, "stck_lwpr"), number(row, "stck_clpr"), number(row, "acml_vol"));
                var old = candles.putIfAbsent(date, candle);
                if (old != null && !old.equals(candle)) throw new IllegalArgumentException("Conflicting bars");
            }
            start = end.plusDays(1);
        }
        return new History(symbol, venue, period, basis, from, to, List.copyOf(candles.values()), now());
    }
}
