package com.stock.api.market.stream;

import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.recovery.MarketRecovery.Status;
import java.time.Instant;
import java.util.Objects;

/** Internal events. The subscription key separates live and demo data even for the same trading day. */
public sealed interface MarketEvent {
    SubscriptionKey key();
    default MarketDataProvider.Source source() { return key().source(); }
    long generation();
    Instant receivedAt();
    Status status();

    record Trade(SubscriptionKey key, long generation, Instant receivedAt, Status status,
                 TradeTick tick) implements MarketEvent {
        public Trade {
            validate(key, generation, receivedAt, status, Channel.TRADE, tick.symbol());
            if (!key.market().tradingDay().equals(tick.date()))
                throw new IllegalArgumentException("Mismatched trade date");
        }
    }

    record Book(SubscriptionKey key, long generation, Instant receivedAt, Status status,
                OrderBook book) implements MarketEvent {
        public Book {
            validate(key, generation, receivedAt, status, Channel.BOOK, book.symbol());
        }
    }

    private static void validate(SubscriptionKey key, long generation, Instant receivedAt,
                                 Status status, Channel channel, String symbol) {
        Objects.requireNonNull(receivedAt);
        Objects.requireNonNull(status);
        if (generation < 1 || key.channel() != channel || !key.market().symbol().equals(symbol))
            throw new IllegalArgumentException("Mismatched subscription");
    }
}
