package com.stock.api.order.port;

import com.stock.api.market.model.MarketKey;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

/** Read-only adapter to the account service. A missing or inactive owner must fail closed. */
public interface AccountReader {
    Capacity requireOwnedCapacity(Long userId, Long accountId, MarketKey market, long limitPrice);

    default Capacity requireOwnedCapacity(Long userId, Long accountId, MarketKey market, long limitPrice,
                                           OrderGateway.Side side) {
        return requireOwnedCapacity(userId, accountId, market, limitPrice);
    }

    /** Only for a manually confirmed limit buy, at the exact reviewed price. */
    default Capacity requireManualBuyCapacity(Long userId, Long accountId, MarketKey market, long limitPrice,
                                              long upperPrice) {
        return requireOwnedCapacity(userId, accountId, market, limitPrice, OrderGateway.Side.BUY);
    }

    /** Real account display only. Never seed or settle simulated orders with this balance. */
    record Capacity(BigDecimal buyingPower, long maxBuyQuantity, long sellableQuantity, Instant asOf) {
        public Capacity {
            Objects.requireNonNull(asOf);
            if (buyingPower.signum() < 0 || maxBuyQuantity < 0 || sellableQuantity < 0)
                throw new IllegalArgumentException("Invalid capacity");
        }
    }
}
