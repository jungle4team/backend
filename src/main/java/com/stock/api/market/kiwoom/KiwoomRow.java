package com.stock.api.market.kiwoom;

import com.stock.api.market.model.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static com.stock.api.market.stream.MarketDataProvider.KST;

/** Wire columns are the channel followed by the original recorder columns as strings. */
record KiwoomRow(long seq, Instant received, String symbol, LocalTime time,
                 TradeTick trade, OrderBook book, String cumulativeValue) {
    static Instant instant(long us) {
        return Instant.ofEpochSecond(us / 1_000_000L, us % 1_000_000L * 1000);
    }

    static KiwoomRow parse(List<String> f, LocalDate day, Instant now, MarketPhase phase, String operation) {
        return parse(f, day, now, phase, operation, MarketKey.Venue.KRX);
    }

    static KiwoomRow parse(List<String> f, LocalDate day, Instant now, MarketPhase phase, String operation,
                            MarketKey.Venue venue) {
        if (f.isEmpty()) throw new IllegalArgumentException();
        String kind = f.getFirst();
        int width = switch (kind) { case "T" -> 17; case "B" -> 70; case "I" -> 6; default -> 0; };
        if (width != f.size()) throw new IllegalArgumentException();
        long seq = positive(f.get(1));
        var received = instant(positive(f.get(2)));
        var symbol = f.get(4);
        String raw = f.get(5);
        if (!received.atZone(KST).toLocalDate().equals(day) || received.isAfter(now.plusSeconds(3))
                || !day.format(DateTimeFormatter.BASIC_ISO_DATE).equals(f.get(3)) || raw.length()!=6)
            throw new IllegalArgumentException();
        var time = LocalTime.of(Integer.parseInt(raw,0,2,10), Integer.parseInt(raw,2,4,10),
                                Integer.parseInt(raw,4,6,10));
        boolean krx = venue == MarketKey.Venue.KRX;
        if (time.isBefore(krx ? LocalTime.of(9,0) : LocalTime.of(8,0))
                || !time.isBefore(krx ? LocalTime.of(15,31) : LocalTime.of(20,1)))
            throw new IllegalArgumentException();
        if (kind.equals("I")) {
            if (!Set.of("001","101","201").contains(symbol)) throw new IllegalArgumentException();
            return new KiwoomRow(seq,received,symbol,time,null,null,null);
        }
        if (!StockSymbol.valid(symbol)) throw new IllegalArgumentException();
        if (kind.equals("T")) {
            long price = magnitude(f.get(6)), qty = magnitude(f.get(7));
            if (price == 0 || qty == 0) throw new IllegalArgumentException();
            var tick = new TradeTick(symbol, day, time, price, qty, quantity(f.get(8)), 0,
                    operation, null, null, venue.name(), phase, null, changePercent(price, f.get(12), f.get(16)));
            return new KiwoomRow(seq,received,symbol,time,tick,null,f.get(9));
        }
        var asks = new ArrayList<OrderBook.Level>(10);
        var bids = new ArrayList<OrderBook.Level>(10);
        for (int i=6; i<46; i+=4) {
            asks.add(new OrderBook.Level(magnitude(f.get(i)), quantity(f.get(i+1))));
            bids.add(new OrderBook.Level(magnitude(f.get(i+2)), quantity(f.get(i+3))));
        }
        var book = new OrderBook(symbol,time,asks,bids,quantity(f.get(66)),quantity(f.get(68)),
                0,0,0,null,venue.name(),phase);
        return new KiwoomRow(seq,received,symbol,time,null,book,null);
    }

    // FID 11 is signed. A missing or contradictory FID 25 must not discard a valid trade.
    private static BigDecimal changePercent(long price, String signed, String code) {
        if (signed == null || signed.isBlank() || code == null) return null;
        try {
            long delta = Long.parseLong(signed);
            boolean consistent = switch (code) {
                case "1", "2" -> delta > 0;
                case "3" -> delta == 0;
                case "4", "5" -> delta < 0;
                default -> false;
            };
            long reference = Math.subtractExact(price, delta);
            if (!consistent || reference <= 0) return null;
            return BigDecimal.valueOf(delta).movePointRight(2)
                    .divide(BigDecimal.valueOf(reference), 2, RoundingMode.HALF_UP);
        } catch (NumberFormatException | ArithmeticException invalid) {
            return null;
        }
    }

    private static long positive(String s) {
        long value = Long.parseLong(s);
        if (value <= 0) throw new IllegalArgumentException();
        return value;
    }

    private static long quantity(String s) {
        long value = Long.parseLong(s);
        if (value < 0) throw new IllegalArgumentException();
        return value;
    }

    private static long magnitude(String s) { return Math.absExact(Long.parseLong(s)); }
}
