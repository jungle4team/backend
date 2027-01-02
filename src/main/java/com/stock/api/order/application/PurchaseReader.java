package com.stock.api.order.application;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.kis.KisProfiles;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Reads committed ledger entries only. No balance refresh, order submission or broker call. */
@Service
@Profile({KisProfiles.PERSONAL_PURCHASES, "demo & mock-orders & !prod"})
public class PurchaseReader {
    public sealed interface Buyer permits Personal, Replay {}
    public record Personal(long userId, long accountId) implements Buyer {}
    public record Replay(long userId, UUID accountId) implements Buyer {}
    public record Purchase(UUID orderId, String symbol, LocalDate tradingDay, Instant boughtAt, boolean filled) {}

    private final JdbcClient db;
    private final Optional<KisAccountResolver> accounts;

    public PurchaseReader(JdbcClient db, Optional<KisAccountResolver> accounts) {
        this.db = db;
        this.accounts = accounts;
    }

    public Purchase require(Buyer buyer, UUID orderId) {
        var order = query(buyer, orderId, null, 1).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!order.filled()) throw new ResponseStatusException(HttpStatus.CONFLICT);
        return order;
    }

    public List<Purchase> recent(Buyer buyer, String symbol, int limit) {
        return query(buyer, null, symbol, limit);
    }

    private List<Purchase> query(Buyer buyer, UUID orderId, String symbol, int limit) {
        var statement = switch (buyer) {
            case Replay r -> db.sql(REPLAY).param("member", r.userId()).param("account", r.accountId());
            case Personal p -> {
                accounts.orElseThrow().lockActiveBinding(p.userId(), p.accountId());
                yield db.sql(PERSONAL).param("member", p.userId()).param("account", p.accountId());
            }
        };
        return statement.param("target", orderId).param("ticker", symbol).param("count", limit)
                .query((rs, n) -> {
                    var at = rs.getTimestamp("bought_at");
                    return new Purchase(rs.getObject("root_id", UUID.class), rs.getString("symbol"),
                            rs.getObject("trading_day", LocalDate.class), at == null ? null : at.toInstant(),
                            rs.getBoolean("filled"));
                }).list();
    }

    private static final String REPLAY = """
            SELECT o.id root_id, o.symbol, o.trading_day, min(e.traded_at::timestamptz) bought_at,
                   count(e.execution_id)>0 filled
            FROM virtual_orders o LEFT JOIN virtual_executions e ON e.order_id=o.id
                AND o.state IN ('PARTIALLY_FILLED','FILLED','CANCELED')
            WHERE o.user_id=:member AND o.account_id=:account AND o.side='BUY'
                AND (o.id=:target OR o.symbol=:ticker)
            GROUP BY o.id
            HAVING o.id=:target OR count(e.execution_id)>0
            ORDER BY trading_day DESC, bought_at DESC NULLS LAST, root_id LIMIT :count
            """;

    // Every revision belongs to one original purchase. Only the latest cumulative row of each
    // order is evidence of quantity. A partial set of notices cannot establish a first fill time.
    private static final String PERSONAL = """
            WITH RECURSIVE ancestors AS (
                SELECT id, original_id FROM live_orders
                WHERE id=:target AND user_id=:member AND account_id=:account
                  AND side='BUY' AND action_kind<>'CANCEL'
                UNION
                SELECT p.id, p.original_id FROM ancestors child JOIN live_orders p ON p.id=child.original_id
                WHERE p.user_id=:member AND p.account_id=:account AND p.side='BUY' AND p.action_kind<>'CANCEL'
            ), family AS (
                SELECT o.id root_id, o.id, o.symbol, o.trading_day, o.state, o.quantity
                FROM live_orders o
                WHERE o.user_id=:member AND o.account_id=:account AND o.side='BUY' AND o.original_id IS NULL
                  AND (o.symbol=:ticker OR o.id=(SELECT id FROM ancestors WHERE original_id IS NULL))
                UNION ALL
                SELECT f.root_id, r.id, r.symbol, r.trading_day, r.state, r.quantity
                FROM family f JOIN live_orders r ON r.original_id=f.id
                WHERE r.action_kind='REVISE' AND r.user_id=:member AND r.account_id=:account AND r.side='BUY'
            ), fills AS (
                SELECT f.*, e.filled>0 AND e.state=f.state
                         AND e.filled+e.remaining+e.canceled+e.rejected=f.quantity AS confirmed,
                       n.first_time,
                       n.qty=e.filled AND (e.filled_amount_krw IS NULL OR e.filled_amount_krw=n.amount) AS matched
                FROM family f
                LEFT JOIN LATERAL (
                    SELECT * FROM live_executions WHERE order_id=f.id ORDER BY sequence_no DESC LIMIT 1
                ) e ON true
                LEFT JOIN LATERAL (
                    SELECT min(notice_time) first_time, sum(quantity) qty, sum(quantity::numeric*price) amount
                    FROM live_execution_notices WHERE order_id=f.id AND event_type='FILL'
                ) n ON true
            )
            SELECT root_id, symbol, trading_day, coalesce(bool_or(confirmed),false) filled,
                   -- A notice can arrive before its cumulative row. Never date the family from a later revision.
                   CASE WHEN bool_and(matched IS TRUE) FILTER (WHERE confirmed)
                              AND min(first_time) = min(first_time) FILTER (WHERE confirmed)
                        THEN (trading_day + min(first_time)) AT TIME ZONE 'Asia/Seoul' END bought_at
            FROM fills GROUP BY root_id,symbol,trading_day
            HAVING bool_or(id=:target) OR (symbol=:ticker AND bool_or(confirmed))
            ORDER BY trading_day DESC, bought_at DESC NULLS LAST, root_id LIMIT :count
            """;
}
