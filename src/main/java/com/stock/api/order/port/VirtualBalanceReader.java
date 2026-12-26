package com.stock.api.order.port;

import com.stock.api.market.model.StockSymbol;
import com.stock.api.order.port.OrderGateway.VirtualAccount;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;

/** Read-only view for D. E owns reservations and settlement in the same transaction as the order. */
public interface VirtualBalanceReader {
    /** Unknown virtual accounts fail closed. Only the authenticated session's internal ID is allowed. */
    Balance balance(VirtualAccount account);

    /** KRW and shares. Totals include reservations. */
    record Balance(VirtualAccount account, long cash, long reservedCash, Map<String, Position> positions) {
        public Balance {
            Objects.requireNonNull(account);
            positions = Map.copyOf(positions);
            if (reservedCash < 0 || cash < reservedCash
                    || positions.keySet().stream().anyMatch(s -> !StockSymbol.valid(s)))
                throw new IllegalArgumentException("Invalid virtual balance");
        }

        public long availableCash() { return cash - reservedCash; }

        public Position position(String symbol) { return positions.getOrDefault(symbol, Position.EMPTY); }
    }

    record Position(long quantity, long reservedQuantity, BigDecimal averagePrice) {
        private static final Position EMPTY = new Position(0, 0, BigDecimal.ZERO);

        public Position {
            if (reservedQuantity < 0 || quantity < reservedQuantity || averagePrice.signum() < 0
                    || (quantity == 0) != (averagePrice.signum() == 0))
                throw new IllegalArgumentException("Invalid virtual position");
        }

        public long sellableQuantity() { return quantity - reservedQuantity; }
    }
}
