package com.stock.api.market.web;

import com.stock.api.market.stream.ChartSubscription;
import com.stock.api.market.candle.CandleHistory;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import java.security.Principal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Resolve only verified server principals. Bind history and openChart to the same authorized feed. */
@FunctionalInterface
public interface MarketAccess {
    Optional<Scope> authorize(Principal principal);

    default void release(Scope scope) {}

    /** Server-issued quote feed identity. It grants no access to private orders or balances. */
    record Scope(long feedId, Source source, LocalDate tradingDay, Clock marketClock,
                 long channelMs, Function<MarketKey, ? extends ChartSubscription> openChart,
                 CandleHistory history, BooleanSupplier authorized, Set<MarketKey.Venue> venues) {
        public Scope(long feedId, Source source, LocalDate tradingDay, Clock marketClock, long channelMs,
                     Function<MarketKey, ? extends ChartSubscription> openChart,
                     CandleHistory history, BooleanSupplier authorized) {
            this(feedId, source, tradingDay, marketClock, channelMs, openChart, history, authorized,
                    Set.of(MarketKey.Venue.values()));
        }

        public Scope {
            venues = Set.copyOf(venues);
            if (feedId <= 0 || channelMs <= 0) throw new IllegalArgumentException();
            Objects.requireNonNull(source);
            Objects.requireNonNull(tradingDay);
            Objects.requireNonNull(marketClock);
            Objects.requireNonNull(openChart);
            Objects.requireNonNull(history);
            Objects.requireNonNull(authorized);
        }
    }
}
