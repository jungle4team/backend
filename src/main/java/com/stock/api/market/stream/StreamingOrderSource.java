package com.stock.api.market.stream;

import com.stock.api.auth.AccountSession;
import com.stock.api.market.model.MarketKey;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/** Authenticated streaming market with a local, generation-bound check at the dispatch boundary. */
public interface StreamingOrderSource {
    record Quote(long price, long lower, long upper, Instant oldest, MarketEvent.Book book) {}

    Runnable selectionGuard(AccountSession login, MarketKey key);
    Supplier<Quote> prepareQuote(AccountSession login, MarketKey key, Duration maxAge);
    Supplier<Instant> prepareCancellation(MarketKey key);
}
