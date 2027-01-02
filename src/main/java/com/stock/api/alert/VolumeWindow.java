package com.stock.api.alert;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.util.ArrayDeque;

/** One symbol, one ordered worker. Only consecutive, completed exchange minutes qualify. */
final class VolumeWindow {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    record Tick(String symbol, Instant exchange, Instant received, long price, long quantity, long cumulative) {}
    record Bar(Instant minute, long close, long volume, long amount, long previousFive) {
        boolean matches(BigDecimal multiple, long minimum) {
            return previousFive > 0 && amount >= minimum &&
                    BigDecimal.valueOf(volume).multiply(BigDecimal.valueOf(5))
                            .compareTo(multiple.multiply(BigDecimal.valueOf(previousFive))) >= 0;
        }
        BigDecimal ratio() {
            return BigDecimal.valueOf(volume).multiply(BigDecimal.valueOf(5))
                    .divide(BigDecimal.valueOf(previousFive), 4, RoundingMode.HALF_UP);
        }
    }

    private final ArrayDeque<Long> history = new ArrayDeque<>(5);
    private Tick last;
    private Instant minute;
    private boolean complete;
    private long volume, amount;

    // A reconnect, missing minute or cumulative gap invalidates the whole baseline.
    void reset() {
        history.clear();
        last = null;
        minute = null;
        volume = amount = 0;
    }

    boolean obsolete(Tick tick) {
        return last != null && (tick.exchange.isBefore(last.exchange) || tick.cumulative <= last.cumulative);
    }

    Bar accept(Tick tick) {
        Instant start = tick.exchange.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        if (obsolete(tick)) return null;
        if (last != null) {
            if (tick.cumulative - last.cumulative != tick.quantity
                    || start.isAfter(minute.plusSeconds(60))) reset();
        }
        Bar closed = null;
        if (minute == null) {
            // Do not count a partial first minute when attaching to a feed already in progress.
            complete = tick.cumulative == tick.quantity || tick.exchange.equals(start);
        } else if (!minute.equals(start)) {
            if (complete) {
                if (history.size() == 5) {
                    long sum = 0;
                    for (long v : history) sum = Math.addExact(sum, v);
                    closed = new Bar(minute, last.price, volume, amount, sum);
                    history.removeFirst();
                }
                history.addLast(volume);
            }
            complete = true;
            volume = amount = 0;
        }
        minute = start;
        last = tick;
        volume = Math.addExact(volume, tick.quantity);
        amount = Math.addExact(amount, Math.multiplyExact(tick.price, tick.quantity));
        return closed;
    }
}
