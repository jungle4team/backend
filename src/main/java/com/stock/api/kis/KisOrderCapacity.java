package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.order.port.AccountReader;
import com.stock.api.order.port.OrderGateway.Side;
import java.math.BigDecimal;
import java.time.InstantSource;
import java.util.Objects;

/** Submit-time reads only. A limit reference must never increase the cash-only ceiling. */
public final class KisOrderCapacity implements AccountReader {
    private final KisAuthenticatedClient client;
    private final InstantSource clock;

    public KisOrderCapacity(KisAuthenticatedClient client, InstantSource clock) {
        this.client = Objects.requireNonNull(client);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override public Capacity requireOwnedCapacity(Long userId, Long accountId, MarketKey key, long price) {
        return requireOwnedCapacity(userId, accountId, key, price, null);
    }

    @Override public Capacity requireOwnedCapacity(Long userId, Long accountId, MarketKey key, long price, Side side) {
        if (key.venue() != MarketKey.Venue.KRX || userId == null || userId <= 0 || accountId == null || accountId <= 0)
            throw new IllegalArgumentException("Expected a domestic cash account");
        // Include token refresh, broker calls and queue time in the freshness check.
        var started = clock.instant();
        if (side == Side.SELL)
            return new Capacity(BigDecimal.ZERO, 0, sellable(userId, accountId, key), started);
        var buy = client.executeRead(userId, accountId, new KisReadRequest.BuyableAmount(key.symbol(), price));
        var limit = buy.limitReference();
        if (!key.symbol().equals(buy.symbol()) || limit == null || limit.limitPriceKrw() != price)
            throw new IllegalStateException("Unconfirmed purchase capacity");
        return new Capacity(buy.buyableAmountKrw().min(limit.buyableAmountKrw()),
                Math.min(buy.buyableQuantity(), limit.buyableQuantity()),
                side == Side.BUY ? 0 : sellable(userId, accountId, key), started);
    }

    private long sellable(long userId, long accountId, MarketKey key) {
        var sell = client.executeRead(userId, accountId, new KisReadRequest.SellableQuantity(key.symbol()));
        if (!key.symbol().equals(sell.symbol())) throw new IllegalStateException("Unconfirmed sale capacity");
        return sell.sellableQuantity();
    }
}
