package com.stock.api.order.kis;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.Key;
import com.stock.api.order.port.OrderGateway.LimitOrder;
import com.stock.api.order.port.OrderGateway.Side;
import java.time.LocalDate;
import java.util.Objects;

/** Internal commands after D's authorization, confirmation and risk checks. Domestic cash orders. */
public sealed interface KisOrder {
    Key key();
    LocalDate tradingDay();
    long quantity();
    default Venue venue() { return Venue.KRX; }

    sealed interface Price {}
    record Limit(long won) implements Price {
        public Limit {
            if (won <= 0) throw new IllegalArgumentException("Invalid limit");
        }
    }
    enum Market implements Price { INSTANCE }

    record Cash(Key key, LocalDate tradingDay, String symbol, Side side, Price price, long quantity, Venue venue)
            implements KisOrder {
        public Cash(Key key, LocalDate tradingDay, String symbol, Side side, Price price, long quantity) {
            this(key, tradingDay, symbol, side, price, quantity, Venue.KRX);
        }

        public Cash {
            if (venue != Venue.KRX && (venue != Venue.NXT || !(price instanceof Limit)))
                throw new UnsupportedOrder("Unsupported cash route");
            validate(key, tradingDay, quantity);
            Objects.requireNonNull(side);
            Objects.requireNonNull(price);
            if (!StockSymbol.valid(symbol)) throw new UnsupportedOrder("Expected six-character KRX symbol");
        }

        public Cash(LimitOrder order) {
            this(order.key(), order.tradingDay(), order.symbol(), order.side(),
                    new Limit(order.limitPrice()), order.quantity(), order.venue());
        }
    }

    /** A new action key for each change. quantity is the approved amount, never the initial total. */
    sealed interface Change extends KisOrder {
        Key original();
    }

    record Revise(Key key, LocalDate tradingDay, Key original, Price price, long quantity) implements Change {
        public Revise {
            validateChange(key, tradingDay, original, quantity);
            Objects.requireNonNull(price);
        }
    }

    record Cancel(Key key, LocalDate tradingDay, Key original, long quantity,
                  KisOrderTransport.CancelTarget target) implements Change {
        public Cancel(Key key, LocalDate tradingDay, Key original, long quantity) {
            this(key, tradingDay, original, quantity, null);
        }
        public Cancel { validateChange(key, tradingDay, original, quantity); }
    }

    final class UnsupportedOrder extends IllegalArgumentException {
        public UnsupportedOrder(String message) { super(message); }
    }

    private static void validate(Key key, LocalDate day, long quantity) {
        if (!(key.account() instanceof BrokerAccount)) throw new UnsupportedOrder("Broker account required");
        Objects.requireNonNull(day);
        if (quantity <= 0) throw new IllegalArgumentException("Invalid order quantity");
    }

    private static void validateChange(Key key, LocalDate day, Key original, long quantity) {
        validate(key, day, quantity);
        if (key.equals(original) || !key.account().equals(original.account()))
            throw new IllegalArgumentException("Invalid original order key");
    }
}
