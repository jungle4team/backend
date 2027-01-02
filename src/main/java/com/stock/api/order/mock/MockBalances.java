package com.stock.api.order.mock;

import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

/** Access only under the owning InMemoryMockOrders lock. No real account adapter or external I/O. */
final class MockBalances {
    private final Map<VirtualAccount, Balance> accounts = new HashMap<>();

    void seed(Balance initial) {
        if (initial.reservedCash() != 0 || initial.positions().values().stream().anyMatch(p -> p.reservedQuantity() != 0))
            throw new IllegalArgumentException("Initial reservations must be empty");
        if (accounts.putIfAbsent(initial.account(), initial) != null)
            throw new IllegalStateException("Account already initialized");
    }

    Balance get(VirtualAccount account) {
        var balance = accounts.get(account);
        if (balance == null) throw new NoSuchElementException("Unknown virtual account");
        return balance;
    }

    private Balance get(LimitOrder order) {
        return get((VirtualAccount) order.key().account());
    }

    Optional<Rejection> reserve(LimitOrder order) {
        var balance = get(order);
        var position = balance.position(order.symbol());
        if (order.side() == Side.BUY && order.quantity() > balance.availableCash() / order.limitPrice())
            return Optional.of(Rejection.INSUFFICIENT_CASH);
        if (order.side() == Side.SELL && order.quantity() > position.sellableQuantity())
            return Optional.of(Rejection.INSUFFICIENT_QUANTITY);
        changeReservation(order, order.quantity());
        return Optional.empty();
    }

    void release(Receipt receipt) {
        changeReservation(receipt.order(), -receipt.remainingQuantity());
    }

    private void changeReservation(LimitOrder order, long delta) {
        var b = get(order);
        if (order.side() == Side.BUY) {
            long reserved = Math.addExact(b.reservedCash(), Math.multiplyExact(order.limitPrice(), delta));
            accounts.put(b.account(), new Balance(b.account(), b.cash(), reserved, b.positions()));
        } else {
            var p = b.position(order.symbol());
            update(b, b.cash(), b.reservedCash(), order.symbol(),
                    new Position(p.quantity(), p.reservedQuantity() + delta, p.averagePrice()));
        }
    }

    // Settle all newly matched levels atomically, rounding the average only once per snapshot.
    void settle(LimitOrder order, List<Execution> added) {
        var b = get(order);
        var p = b.position(order.symbol());
        long amount = 0, filled = 0;
        for (var execution : added) {
            var fill = execution.fill();
            amount = Math.addExact(amount, Math.multiplyExact(fill.price(), fill.quantity()));
            filled = Math.addExact(filled, fill.quantity());
        }
        if (order.side() == Side.BUY) {
            long quantity = Math.addExact(p.quantity(), filled);
            var cost = p.averagePrice().multiply(BigDecimal.valueOf(p.quantity())).add(BigDecimal.valueOf(amount));
            var average = cost.divide(BigDecimal.valueOf(quantity), 8, RoundingMode.HALF_UP).stripTrailingZeros();
            long reserved = b.reservedCash() - Math.multiplyExact(order.limitPrice(), filled);
            update(b, b.cash() - amount, reserved, order.symbol(), new Position(quantity, p.reservedQuantity(), average));
        } else {
            long quantity = p.quantity() - filled;
            update(b, Math.addExact(b.cash(), amount), b.reservedCash(), order.symbol(),
                    new Position(quantity, p.reservedQuantity() - filled,
                            quantity == 0 ? BigDecimal.ZERO : p.averagePrice()));
        }
    }

    private void update(Balance b, long cash, long reserved, String symbol, Position position) {
        var positions = new HashMap<>(b.positions());
        if (position.quantity() == 0) positions.remove(symbol);
        else positions.put(symbol, position);
        accounts.put(b.account(), new Balance(b.account(), cash, reserved, positions));
    }
}
