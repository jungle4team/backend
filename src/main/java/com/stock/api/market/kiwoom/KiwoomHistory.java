package com.stock.api.market.kiwoom;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.quote.QuoteController.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.market.stream.MarketDataProvider.KST;

/** Read-only KRX history. Stored prints are provisional and are never labelled adjusted. */
record KiwoomHistory(JdbcTemplate db, String collector, Path directory) {
    private static final String HEADER = "symbol,basis,tradingDay,open,high,low,close,volume";

    History read(String symbol, Period period, Basis basis, LocalDate from, LocalDate to, Clock clock) {
        if (!StockSymbol.valid(symbol) || from.isAfter(to) || to.isAfter(LocalDate.now(clock.withZone(KST))))
            throw new IllegalArgumentException();
        var days = new TreeMap<LocalDate,Candle>();
        var provisional = new ArrayList<LocalDate>();
        if (basis == Basis.ORIGINAL) {
            db.query("""
                    SELECT trading_day, (array_agg(open ORDER BY minute))[1], max(high), min(low),
                           (array_agg(close ORDER BY minute DESC))[1], sum(volume)
                    FROM kiwoom_minutes
                    WHERE collector=? AND symbol=? AND trading_day BETWEEN ? AND ?
                    GROUP BY trading_day ORDER BY trading_day
                    """, (org.springframework.jdbc.core.RowCallbackHandler) r -> {
                var day = r.getObject(1,LocalDate.class);
                days.put(day,new Candle(day,r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getLong(6)));
                provisional.add(day);
            },collector,symbol,from,to);
        }
        var path = directory == null ? null : directory.resolve(symbol+"."+basis+".csv");
        if (path != null && !Files.notExists(path)) {
            var verified = dailyFile(path,symbol,basis);
            days.putAll(verified.subMap(from,true,to,true));
            provisional.removeIf(verified::containsKey);
        } else if (basis == Basis.ADJUSTED) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }

        // Clip before grouping. The last observed trading date labels each returned period.
        var bars = new LinkedHashMap<LocalDate,Candle>();
        days.forEach((day,bar) -> {
            var key = switch (period) {
                case DAILY -> day;
                case WEEKLY -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                case MONTHLY -> day.withDayOfMonth(1);
            };
            bars.merge(key,bar,(a,b) -> new Candle(b.tradingDay(),a.open(),Math.max(a.high(),b.high()),
                    Math.min(a.low(),b.low()),b.close(),Math.addExact(a.volume(),b.volume())));
        });
        return new History(symbol,Venue.KRX,period,basis,from,to,List.copyOf(bars.values()),
                clock.instant().atZone(KST).toOffsetDateTime(),List.copyOf(provisional));
    }

    private static NavigableMap<LocalDate,Candle> dailyFile(Path path,String symbol,Basis basis) {
        var result = new TreeMap<LocalDate,Candle>();
        try {
            if (!Files.isRegularFile(path) || Files.size(path)>4_000_000) throw new IOException();
            try (var reader=Files.newBufferedReader(path)) {
                if (!HEADER.equals(reader.readLine())) throw new IOException();
                for (String line; (line=reader.readLine())!=null;) {
                    var f=line.split(",",-1);
                    if (f.length!=8 || !symbol.equals(f[0]) || !basis.name().equals(f[1])) throw new IOException();
                    var day=LocalDate.parse(f[2]);
                    var bar=new Candle(day,Long.parseLong(f[3]),Long.parseLong(f[4]),Long.parseLong(f[5]),
                            Long.parseLong(f[6]),Long.parseLong(f[7]));
                    if (bar.low()<=0 || bar.low()>Math.min(bar.open(),bar.close())
                            || bar.high()<Math.max(bar.open(),bar.close()) || bar.volume()<0
                            || result.putIfAbsent(day,bar)!=null) throw new IOException();
                }
            }
        } catch (IOException | NumberFormatException | java.time.DateTimeException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }
        return result;
    }
}
