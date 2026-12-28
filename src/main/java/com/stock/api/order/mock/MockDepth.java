package com.stock.api.order.mock;

import com.stock.api.market.model.OrderBook.Level;
import com.stock.api.order.port.OrderGateway.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One side of a virtual account's book. Prices can move between levels across snapshots. */
final class MockDepth {
    private final Map<Long, Long> consumed = new HashMap<>();
    private final List<Level> levels = new ArrayList<>(10);

    void refresh(List<Level> snapshot, boolean asks) {
        levels.clear();
        long previous = asks ? 0 : Long.MAX_VALUE;
        for (var level : snapshot) {
            long price = level.price();
            // Use only the correctly ordered prefix. Never count a duplicate price twice.
            if (price <= 0 || level.quantity() <= 0 || (asks ? price <= previous : price >= previous)) break;
            previous = price;
            levels.add(level);
            consumed.computeIfPresent(price, (ignored, used) -> Math.min(used, level.quantity()));
        }
        // A malformed suffix leaves the prefix tradable but cannot prove any withdrawal.
        // Only trailing (0, 0) slots mark the end of a short book.
        for (int i = levels.size(); i < snapshot.size(); i++) {
            var slot = snapshot.get(i);
            if (slot.price() != 0 || slot.quantity() != 0) return;
        }
        // A price disappearing inside the visible range was withdrawn. If pushed beyond
        // the tenth level, keep its usage until the price can be observed again.
        long edge = previous;
        consumed.keySet().removeIf(price -> (levels.size() < snapshot.size() || (asks ? price <= edge : price >= edge))
                && levels.stream().noneMatch(level -> level.price() == price));
    }

    List<Execution> plan(Receipt current, Instant quotedAt) {
        var order = current.order();
        long remaining = current.remainingQuantity();
        var fills = new ArrayList<Execution>();
        for (var level : levels) {
            long price = level.price();
            if (order.side() == Side.BUY ? price > order.limitPrice() : price < order.limitPrice()) break;
            long quantity = Math.min(remaining, level.quantity() - consumed.getOrDefault(price, 0L));
            if (quantity == 0) continue;
            String id = Integer.toString(current.executions().size() + fills.size() + 1);
            fills.add(new Execution(id, new Fill(price, quantity, quotedAt)));
            remaining -= quantity;
            if (remaining == 0) break;
        }
        return fills;
    }

    void consume(List<Execution> fills) {
        for (var execution : fills) {
            var fill = execution.fill();
            consumed.merge(fill.price(), fill.quantity(), Math::addExact);
        }
    }
}
