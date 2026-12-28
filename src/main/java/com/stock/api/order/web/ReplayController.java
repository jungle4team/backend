package com.stock.api.order.web;

import com.stock.api.common.response.ApiResponse;
import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.*;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.web.VirtualOrderController.View;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("demo & mock-orders & !prod")
class ReplayController {
    private final ReplayRoom room;
    private final VirtualOrderService service;
    private final JdbcTemplate db;

    ReplayController(ReplayRoom room, VirtualOrderService service, JdbcTemplate db) {
        this.room = room;
        this.service = service;
        this.db = db;
    }

    record Account(long cash, long availableCash, long quantity, long sellableQuantity, BigDecimal averagePrice) {}
    record Screen(UUID sessionId, String source, String venue, String symbol, String name, LocalDate tradingDay,
                  LocalTime time, boolean ready, boolean finished, TradeTick tick, OrderBook book,
                  Account balance, List<MinuteCandle> candles, List<View> orders) {}

    private List<View> readOrders(List<UUID> ids) {
        return ids.stream().map(service::find).map(entry -> {
            room.notifyOrder(entry.receipt());
            return View.of(entry);
        }).toList();
    }

    @GetMapping("/api/demo/state")
    ApiResponse<Screen> state() {
        var owner = room.requireOwner();
        var ids = db.queryForList("""
                WITH ranked AS (
                    SELECT o.id, o.state, row_number() OVER (ORDER BY e.id DESC) AS seq
                    FROM virtual_orders o JOIN virtual_order_events e ON e.order_id=o.id AND e.event_type='SUBMITTING'
                    WHERE o.account_id=? AND o.user_id=?
                )
                SELECT id FROM ranked WHERE seq<=50 OR state IN ('SUBMITTING','UNKNOWN','OPEN','PARTIALLY_FILLED')
                ORDER BY seq
                """, UUID.class, owner.account().id(), owner.userId());
        var before = room.client.balance(owner.account());
        var orders = readOrders(ids);
        var balance = room.client.balance(owner.account());
        if (!before.equals(balance)) {
            orders = readOrders(ids);
            balance = room.client.balance(owner.account());
        }
        var position = balance.position(ReplayRoom.SYMBOL);
        var account = new Account(balance.cash(), balance.availableCash(), position.quantity(),
                position.sellableQuantity(), position.averagePrice());
        var view = room.snapshot();
        return new ApiResponse<>(new Screen(room.sessionId, "REPLAY", "KRX", ReplayRoom.SYMBOL, "삼성전자", view.tradingDay(),
                view.time(), view.ready(), view.finished(), view.tick(), view.book(), account, view.candles(), orders));
    }
}
