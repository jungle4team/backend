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
        requireAccount(userId, accountId, key);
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

    private void requireAccount(Long userId, Long accountId, MarketKey key) {
        if (key.venue() == MarketKey.Venue.INTEGRATED || userId == null || userId <= 0 || accountId == null || accountId <= 0)
            throw new IllegalArgumentException("Expected a domestic cash account");
    }

    @Override public Capacity requireManualBuyCapacity(Long userId, Long accountId, MarketKey key, long price,
                                                       long upperPrice) {
        requireAccount(userId, accountId, key);
        var started = clock.instant();
        var quotes = client.executeRead(userId, accountId, new KisReadRequest.ManualCashQuotes(key.symbol(), price));
        var market = quotes.market();
        var limit = quotes.limit();
        var cash = market.noCreditAmount().min(limit.noCreditAmount()).min(market.cash()).min(limit.cash());
        // Market quantity can round down to zero at the daily ceiling. Require independent
        // cash coverage and a positive KIS quantity for the exact reviewed limit.
        boolean pricedAtCeiling = market.quantity() == 0 && market.unitPrice() == upperPrice
                && BigDecimal.valueOf(upperPrice).compareTo(market.noCreditAmount()) > 0;
        boolean covered = price > 1 && price <= upperPrice && limit.unitPrice() == price && limit.quantity() >= 1
                && cash.compareTo(BigDecimal.valueOf(price)) >= 0
                && market.unitPrice() > 0 && (market.quantity() >= 1 || pricedAtCeiling);
        // The market quote may assume the upper price. Use the exact limit quantity,
        // bounded independently by the cash available in both responses.
        long quantity = covered ? cash.divideToIntegralValue(BigDecimal.valueOf(price))
                .min(BigDecimal.valueOf(limit.quantity())).longValueExact() : 0;
        return new Capacity(cash, quantity, 0, started);
    }

    private long sellable(long userId, long accountId, MarketKey key) {
        var sell = client.executeRead(userId, accountId, new KisReadRequest.SellableQuantity(key.symbol()));
        if (!key.symbol().equals(sell.symbol())) throw new IllegalStateException("Unconfirmed sale capacity");
        return sell.sellableQuantity();
    }
}
