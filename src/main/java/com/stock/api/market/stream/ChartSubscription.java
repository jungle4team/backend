package com.stock.api.market.stream;

import com.stock.api.market.model.MarketKey.Venue;
import java.util.Optional;

/** One authorized tab. Implementations reject events from retired subscription generations. */
public interface ChartSubscription extends AutoCloseable, LatestTickSource {
    enum BookState { WAITING, READY, STALE, NO_CAPACITY, REJECTED, TIMED_OUT }
    record View(Venue selected, BookState state, Optional<MarketEvent.Book> book) {}

    View select(Venue venue);
    View view();
    boolean accepts(SubscriptionKey key, long generation);
    default boolean accepts(MarketEvent.Trade event) { return accepts(event.key(), event.generation()); }
    @Override void close();
}
