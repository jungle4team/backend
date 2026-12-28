package com.stock.api.auth;

import com.stock.api.kis.LiveMarketHealth;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.quote.KisQuoteSource;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.order.guard.LiveOrderGuard.Market;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.time.*;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Remote observations precede the order reservation. The returned supplier performs local checks only. */
@Component
@Profile("local & !prod & !demo & !mock-orders")
record KrxOrderMarket(KisQuoteSource source, KrxSessions sessions, Optional<LiveMarketHealth> health) {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    Supplier<Market> prepare(long user, BrokerAccount account, MarketKey key, long limit,
                             LiveOrderController.Server server) {
        return prepare(user, account, key, limit, server, false);
    }

    enum ViBlock { ACTIVE, NO_HISTORY, UNCONFIRMED }

    static final class InterruptedMarket extends IllegalStateException {
        final ViBlock reason;
        InterruptedMarket(ViBlock reason) { this.reason = reason; }
    }

    Supplier<Market> prepareMarketPrice(long user, BrokerAccount account, MarketKey key,
                                        LiveOrderController.Server server) {
        return prepare(user, account, key, 0, server, true);
    }

    private Supplier<Market> prepare(long user, BrokerAccount account, MarketKey key, long limit,
                                     LiveOrderController.Server server, boolean marketPrice) {
        var clock = server.clock();
        var day = key.tradingDay();
        if (key.venue() != MarketKey.Venue.KRX || !day.equals(LocalDate.now(clock.withZone(SEOUL))))
            throw new IllegalStateException("Invalid KRX trading date");
        var client = source.bind(user, account.id(), key.symbol(), key.venue(), clock);
        var calendar = client.calendar();
        if (!day.equals(calendar.date()) || !Boolean.TRUE.equals(calendar.openDay()))
            throw new IllegalStateException("Exchange closed or calendar unknown");
        var hours = sessions.sessions().get(day);
        if (hours == null) throw new IllegalStateException("Trading hours unconfirmed");
        var open = day.atTime(hours.open()).atZone(SEOUL).toInstant();
        var end = day.atTime(hours.close()).atZone(SEOUL).toInstant();
        var start = clock.instant();
        if (start.isBefore(open) || !start.isBefore(end)) throw new IllegalStateException("Outside regular hours");
        var price = client.price();
        if (price == null || !Boolean.FALSE.equals(price.temporarilyHalted())
                || price.tradingDay() != null && !day.equals(price.tradingDay())
                || price.lowerLimitPrice() == null || price.upperLimitPrice() == null
                || price.price() < price.lowerLimitPrice() || price.price() > price.upperLimitPrice())
            throw new IllegalStateException("Price or trading status unavailable");
        if (marketPrice) {
            // Check before the local dispatch permit. Its age is bounded by the earlier start instant.
            com.stock.api.market.quote.QuoteController.ViStatus vi;
            try {
                vi = client.viStatus();
            } catch (SecurityException denied) {
                throw denied;
            } catch (RuntimeException unavailable) {
                throw new InterruptedMarket(ViBlock.UNCONFIRMED);
            }
            if (vi == null || !key.symbol().equals(vi.symbol()) || vi.venue() != key.venue()
                    || !day.equals(vi.tradingDay()) || vi.fetchedAt() == null
                    || vi.fetchedAt().toInstant().isBefore(start) || vi.fetchedAt().toInstant().isAfter(clock.instant()))
                throw new InterruptedMarket(ViBlock.UNCONFIRMED);
            // An empty event history has no affirmative evidence of the current state.
            if (vi.triggeredAt() == null && vi.active() == null)
                throw new InterruptedMarket(ViBlock.NO_HISTORY);
            if (Boolean.TRUE.equals(vi.active())) throw new InterruptedMarket(ViBlock.ACTIVE);
            if (vi.active() == null || vi.triggeredAt() == null || vi.releasedAt() == null)
                throw new InterruptedMarket(ViBlock.UNCONFIRMED);
        }
        var status = client.session();
        if (status == null || status.phase() != MarketPhase.REGULAR || status.quoteTime() == null
                || status.tradingDay() != null && !day.equals(status.tradingDay()))
            throw new IllegalStateException("Regular market unconfirmed");
        // KIS may omit the date. Require an active feed keyed by the same KST day even if REST has a date.
        var quote = status.quoteTime().atDate(day).toInstant();
        if (quote.isBefore(open) || quote.isAfter(status.fetchedAt().toInstant()))
            throw new IllegalStateException("Invalid quote time");
        var oldest = quote.isBefore(start) ? quote : start;
        return () -> {
            var limits = server.rules().limits(user, account, key, limit);
            boolean current = health.isPresent() && health.get().eligible(user, account.id(), key);
            var now = clock.instant();
            if (!current || now.isBefore(status.fetchedAt().toInstant()) || !now.isBefore(end)
                    || Duration.between(oldest, now).compareTo(server.maxAge()) >= 0)
                throw new IllegalStateException("Stale or interrupted market");
            return new Market(key, true, status.phase(), end, current, oldest, price.price(), limits.allowed(),
                    price.lowerLimitPrice(), price.upperLimitPrice(), limits.tickSize(), limits.maxQuantity());
        };
    }
}
