package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Objects;
import org.springframework.context.ApplicationEventPublisher;

/** Invoked only after session recovery accepts a frame. Spring listeners must not block the socket. */
final class KisMarketEvents implements KisMarketSession.Events {
    private final SubscriptionKey trades;
    private final SubscriptionKey books;
    private final MarketRecovery recovery;
    private final Clock clock;
    private final ApplicationEventPublisher publisher;

    KisMarketEvents(Long accountId, MarketKey market, MarketRecovery recovery, Clock clock,
                    ApplicationEventPublisher publisher) {
        trades = new SubscriptionKey(accountId, market, Channel.TRADE);
        books = new SubscriptionKey(accountId, market, Channel.BOOK);
        this.recovery = Objects.requireNonNull(recovery);
        this.clock = Objects.requireNonNull(clock);
        this.publisher = Objects.requireNonNull(publisher);
    }

    @Override public void trade(long generation, TradeTick tick) {
        if (today()) publisher.publishEvent(new MarketEvent.Trade(
                trades, generation, clock.instant(), recovery.status(), tick));
    }

    @Override public void book(long generation, OrderBook book) {
        if (today()) publisher.publishEvent(new MarketEvent.Book(
                books, generation, clock.instant(), recovery.status(), book));
    }

    private boolean today() {
        return LocalDate.now(clock).equals(trades.market().tradingDay());
    }
}
