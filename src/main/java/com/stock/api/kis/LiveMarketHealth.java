package com.stock.api.kis;

import com.stock.api.auth.AccountSession;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketEvent;
import java.util.Optional;

/** Synchronous, local check. Called again after the order permit has been acquired. */
@FunctionalInterface
public interface LiveMarketHealth {
    /** Automated triggers must have a recent print. */
    boolean eligible(long userId, MarketKey key);

    enum ManualStatus { READY, DISCONNECTED, WRONG_VIEW, TRADE_UNSAFE, BOOK_STALE, BOOK_EMPTY }

    /** Explicitly opted-in reviewed limits only. No automatic fallback from an invalid tick. */
    default ManualStatus manualLimit(long userId, MarketKey key) { return ManualStatus.DISCONNECTED; }

    /** Read only an existing, synchronized book selected in this login session. */
    default Optional<MarketEvent.Book> selectedBook(AccountSession login, MarketKey key) {
        return Optional.empty();
    }
}
