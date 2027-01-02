package com.stock.api.kis;

import com.stock.api.kis.KisLayout.Book;
import com.stock.api.kis.KisLayout.Trade;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.TradeTick;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static com.stock.api.market.model.MarketPhase.*;

/** A single record in a possibly batched, caret-delimited domestic quote frame. */
record KisQuote(String[] fields, int offset) {
    private static final Pattern CHANGE = Pattern.compile("[+-]?[0-9]{1,12}(?:[.][0-9]{1,6})?");
    private static final Pattern PERCENT = Pattern.compile("[+]?[0-9]{1,12}(?:[.][0-9]{1,6})?");
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("HHmmss").withResolverStyle(ResolverStyle.STRICT);

    private String get(Enum<?> field) { return fields[offset + field.ordinal()]; }
    private long number(Enum<?> field) { return Long.parseLong(get(field)); }
    private long optional(Enum<?> field) { return get(field).isBlank() ? 0 : number(field); }

    // A missing indicator must not discard a valid trade or turn into a zero reading.
    private BigDecimal tradeStrength() {
        String value = get(Trade.CTTR).strip();
        return PERCENT.matcher(value).matches() ? new BigDecimal(value) : null;
    }

    private BigDecimal changePercent() {
        String value = get(Trade.PRDY_CTRT).strip();
        return CHANGE.matcher(value).matches() ? new BigDecimal(value) : null;
    }

    private static MarketPhase phase(String hour, String market) {
        return switch (hour) {
            case "A" -> AFTER_INDICATIVE;
            case "B" -> PRE_OPEN_INDICATIVE;
            case "C" -> INDICATIVE_OR_VI;
            case "D" -> AFTER_HOURS_INDICATIVE;
            case "0" -> switch (market) {
                case "1" -> PRE_OPEN;
                case "2" -> REGULAR;
                case "3" -> AFTER_HOURS;
                case "5" -> CLOSING;
                default -> UNKNOWN;
            };
            default -> UNKNOWN;
        };
    }

    TradeTick trade() {
        String hour = get(Trade.HOUR_CLS_CODE), market = get(Trade.MARKET_CLS_CODE);
        String operating = get(Trade.NEW_MKOP_CLS_CODE), halt = get(Trade.TRHT_YN);
        MarketPhase status = phase(hour, market);
        if ("Y".equals(halt)) status = HALTED;
        else if (!"N".equals(halt)) status = UNKNOWN;
        else if (status == REGULAR && !"20".equals(operating)) {
            status = switch (operating) {
                case "10" -> PRE_OPEN;
                case "21" -> CLOSING;
                case "30", "40" -> AFTER_HOURS;
                default -> UNKNOWN;
            };
        }
        return new TradeTick(get(Trade.MKSC_SHRN_ISCD),
                LocalDate.parse(get(Trade.BSOP_DATE), DateTimeFormatter.BASIC_ISO_DATE),
                LocalTime.parse(get(Trade.STCK_CNTG_HOUR), TIME), number(Trade.STCK_PRPR),
                number(Trade.CNTG_VOL), number(Trade.ACML_VOL), optional(Trade.VI_STND_PRC),
                operating, halt, hour, market, status, tradeStrength(), changePercent());
    }

    private List<OrderBook.Level> levels(Book price, Book size) {
        var levels = new ArrayList<OrderBook.Level>(10);
        for (int i = 0; i < 10; i++) {
            levels.add(new OrderBook.Level(Long.parseLong(fields[offset + price.ordinal() + i]),
                    Long.parseLong(fields[offset + size.ordinal() + i])));
        }
        return levels;
    }

    OrderBook book() {
        return book(Venue.KRX);
    }

    OrderBook book(Venue venue) {
        // Only KRX has MARKET_CLS_CODE here. Non-KRX suffixes contain midpoint/auction data.
        String hour = get(Book.HOUR_CLS_CODE);
        String market = venue == Venue.KRX ? get(Book.MARKET_CLS_CODE) : "";
        return new OrderBook(get(Book.MKSC_SHRN_ISCD), LocalTime.parse(get(Book.BSOP_HOUR), TIME),
                levels(Book.ASKP1, Book.ASKP_RSQN1), levels(Book.BIDP1, Book.BIDP_RSQN1),
                number(Book.TOTAL_ASKP_RSQN), number(Book.TOTAL_BIDP_RSQN),
                optional(Book.ANTC_CNPR), optional(Book.ANTC_CNQN), number(Book.ACML_VOL),
                hour, market, phase(hour, market));
    }
}
