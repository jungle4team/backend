package com.stock.api.market.kiwoom;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.stream.*;
import com.stock.api.order.guard.OrderBlock;
import java.time.*;
import java.util.Map;
import java.util.HashMap;

import static com.stock.api.market.stream.MarketDataProvider.KST;
import static com.stock.api.order.guard.OrderBlock.Reason.*;

/** A complete risk snapshot accompanies each real-time frame. Missing fields never imply permission. */
record KiwoomLiveChecks(Instant pulse, Map<String, Instrument> instruments) {
    record Instrument(Instant observed, long lower, long upper, boolean halted, boolean viActive) {
        Instrument {
            if (lower <= 0 || upper <= lower) throw new IllegalArgumentException();
        }
    }

    KiwoomLiveChecks {
        instruments = Map.copyOf(instruments);
        for (var entry : instruments.entrySet()) {
            if (!StockSymbol.valid(entry.getKey()) || entry.getValue().observed().isAfter(pulse))
                throw new IllegalArgumentException();
        }
    }

    void validate(Instant now, LocalDate day, KiwoomBridge.Operation op, KiwoomLiveChecks previous) {
        if (op == null || pulse.isAfter(now) || !day.equals(pulse.atZone(KST).toLocalDate())
                || pulse.isBefore(KiwoomRow.instant(op.receivedUs()))
                || previous != null && (pulse.isBefore(previous.pulse)
                || pulse.equals(previous.pulse) && !equals(previous))) throw new IllegalArgumentException();
    }

    // Even if a symbol was absent in an intervening frame, an older safe reading must not clear a halt.
    KiwoomLiveChecks monotonic(Map<String,Instrument> watermark) {
        var accepted = new HashMap<String,Instrument>();
        for (var entry : instruments.entrySet()) {
            var key = entry.getKey();
            var old = watermark.get(key);
            var value = entry.getValue();
            if (old != null && !value.observed.isAfter(old.observed) && !value.equals(old)) continue;
            if (old == null && watermark.size() >= 10000) throw new IllegalArgumentException();
            watermark.put(key,value);
            accepted.put(key,value);
        }
        return new KiwoomLiveChecks(pulse,accepted);
    }

    private static boolean fresh(Instant at, Instant now, Duration age) {
        return !at.isAfter(now) && at.isAfter(now.minus(age));
    }

    // Missing from the complete snapshot means unknown, including when an older update was rejected.
    OrderBlock.Reason reason(String symbol, Instant now, Duration age, Instant opened) {
        var risk = instruments.get(symbol);
        if (risk == null) return RISK_UNCONFIRMED;
        // The collector's observation contract cannot be extended by the general order timeout.
        if (age.compareTo(Duration.ofSeconds(3))>0) age = Duration.ofSeconds(3);
        if (!fresh(pulse,now,age) || !fresh(risk.observed,now,age)
                || risk.observed.isBefore(opened)) return RISK_STALE;
        if (risk.halted) return TRADING_HALTED;
        return risk.viActive ? VI_ACTIVE : null;
    }

    StreamingOrderSource.Quote quote(MarketKey key, Instant now, Duration age, Instant opened,
                                     MarketEvent.Trade trade, MarketEvent.Book book) {
        var reason = reason(key.symbol(),now,age,opened);
        if (reason != null) throw new OrderBlock(reason);
        var risk = instruments.get(key.symbol());
        if (trade == null || book == null
                || !key.equals(trade.key().market()) || !key.equals(book.key().market())
                || trade.status().phase()!=MarketPhase.REGULAR || book.status().phase()!=MarketPhase.REGULAR
                || !book.book().hasExecutableTop()) throw new OrderBlock(MARKET_UNAVAILABLE);
        var printed = LatestTickSource.exchangeTime(trade);
        var quoted = key.tradingDay().atTime(book.book().time()).atZone(KST).toInstant();
        var oldest = java.util.stream.Stream.of(printed, quoted, pulse, risk.observed).min(Instant::compareTo).orElseThrow();
        if (!fresh(oldest,now,age) || oldest.isBefore(opened.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
                || printed.isAfter(trade.receivedAt()) || quoted.isAfter(book.receivedAt())
                || trade.receivedAt().isAfter(now) || book.receivedAt().isAfter(now))
            throw new OrderBlock(MARKET_UNAVAILABLE);
        long ask = book.book().asks().getFirst().price();
        long bid = book.book().bids().getFirst().price();
        long price = trade.tick().price();
        if (price < risk.lower || price > risk.upper || bid < risk.lower || ask > risk.upper || bid >= ask)
            throw new OrderBlock(PRICE_RANGE);
        return new StreamingOrderSource.Quote(price,risk.lower,risk.upper,oldest,book);
    }
}
