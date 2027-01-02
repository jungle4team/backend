package com.stock.api.market.kiwoom;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.market.quote.QuoteController.MarketCalendar;
import java.time.*;
import java.util.List;
import static com.stock.api.market.stream.MarketDataProvider.KST;

/** Only the separate live source can create evidence. A cached day never implies a current session. */
final class KiwoomTradingDay {
    private final KrxSessions schedule;
    private final KiwoomStore store;
    private volatile Instant observed;

    KiwoomTradingDay(KrxSessions schedule, KiwoomStore store) {
        this.schedule = schedule;
        this.store = store;
    }

    boolean regularHours(LocalDate day, Instant now) {
        var hours = schedule.sessions().get(day);
        var local = now.atZone(KST);
        return hours != null && local.toLocalDate().equals(day)
                && !local.toLocalTime().isBefore(hours.open()) && local.toLocalTime().isBefore(hours.close());
    }

    void observe(KiwoomStore.Cursor cursor, List<KiwoomRow> added, Instant now, Duration age,
                 KiwoomBridge.Operation op) {
        var day = cursor.day();
        if (op == null || op.phase() != MarketPhase.REGULAR || !regularHours(day,now)
                || observed != null && regularHours(day,observed)) return;
        var opened = KiwoomRow.instant(op.receivedUs());
        if (!regularHours(day,opened) || opened.isAfter(now)) return;
        for (var row : added) {
            if (row.trade() == null) continue;
            var traded = day.atTime(row.time()).atZone(KST).toInstant();
            if (traded.isBefore(opened.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
                    || traded.isAfter(now) || !traded.isAfter(now.minus(age))
                    || row.received().isAfter(now) || !row.received().isAfter(now.minus(age))) continue;
            store.recordOpen(cursor, row.seq(), traded);
            return;
        }
    }

    MarketCalendar calendar(Clock clock) {
        var now = clock.instant();
        var day = now.atZone(KST).toLocalDate();
        var at = observed;
        if (at == null || !regularHours(day,at)) {
            at = store.observedOpen(day);
            observed = at;
        }
        boolean verified = at != null && !at.isAfter(now) && regularHours(day,at);
        return new MarketCalendar(Venue.KRX,day,verified ? Boolean.TRUE : null,null,null,
                (verified ? at : now).atZone(KST).toOffsetDateTime());
    }
}
