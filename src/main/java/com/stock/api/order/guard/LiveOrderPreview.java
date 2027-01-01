package com.stock.api.order.guard;

import com.stock.api.kis.KisBalanceClient.Balance;
import com.stock.api.order.port.OrderGateway.Side;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** Indicative full fill of this instruction only. Neither value authorizes a trade. */
public record LiveOrderPreview(Long estimatedPrice, BigDecimal projectedWeightPercent) {
    public static final LiveOrderPreview NONE = new LiveOrderPreview(null, null);

    public static LiveOrderPreview estimate(Balance balance, String symbol, Side side, long quantity, long price) {
        if (price <= 0 || quantity <= 0) throw new IllegalArgumentException("Invalid estimate");
        var amount = BigDecimal.valueOf(Math.multiplyExact(price, quantity));
        var unavailable = new LiveOrderPreview(price, null);
        var total = balance.totalAssetsKrw();
        if (total.signum() <= 0) return unavailable;
        // A cash-only fill cannot use the value of the other holdings as cash.
        if (side == Side.BUY && amount.compareTo(total.subtract(balance.holdingsValueKrw())) > 0) return unavailable;
        var current = BigDecimal.ZERO;
        var holdings = BigDecimal.ZERO;
        for (var position : balance.holdings()) {
            var value = position.evaluationAmountKrw();
            if (value.signum() <= 0) return unavailable;
            holdings = holdings.add(value);
            if (symbol.equals(position.symbol())) {
                current = BigDecimal.valueOf(position.quantity()).multiply(BigDecimal.valueOf(price));
                // Keep cash and every other position at their KIS values, repricing this symbol only.
                total = total.subtract(value).add(current);
            }
        }
        if (holdings.compareTo(balance.holdingsValueKrw()) != 0 || total.signum() <= 0) return unavailable;
        var projected = side == Side.BUY ? current.add(amount) : current.subtract(amount);
        if (projected.signum() < 0 || projected.compareTo(total) > 0) return unavailable;
        return new LiveOrderPreview(price, projected.movePointRight(2).divide(total, 2, RoundingMode.HALF_UP));
    }
}
