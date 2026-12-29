package com.stock.api.order.persistence;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.order.execution.ExecutionRecovery.Kind;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.Side;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Only use with the authenticated user and an account resolved on the server. */
public final class JdbcLiveInbox {
    public record Notice(long id, UUID orderId, String symbol, Kind kind, long cumulative,
                         Instant createdAt, Instant readAt, Venue venue, Side side,
                         BigDecimal averageFillPriceKrw, Long remainingQuantity) {}

    private static final String SELECT = """
            SELECT a.*, o.symbol, o.venue, o.side, e.filled_amount_krw, e.remaining
            FROM live_order_alerts a JOIN live_orders o ON o.id=a.order_id
            LEFT JOIN live_executions e ON e.order_id=a.order_id AND e.alert_kind=a.kind
                AND a.kind='FILL' AND e.filled=a.cumulative
            WHERE o.user_id=? AND o.account_id=?
            """;
    private static final RowMapper<Notice> NOTICE = (rs, i) -> {
        var read = rs.getTimestamp("read_at");
        var kind = Kind.valueOf(rs.getString("kind"));
        long cumulative = rs.getLong("cumulative");
        var amount = rs.getBigDecimal("filled_amount_krw");
        var average = amount == null || cumulative == 0 ? null
                : amount.divide(BigDecimal.valueOf(cumulative), 4, RoundingMode.HALF_UP);
        Long remaining = kind == Kind.REJECTION ? Long.valueOf(0) : rs.getObject("remaining", Long.class);
        return new Notice(rs.getLong("id"), rs.getObject("order_id", UUID.class), rs.getString("symbol"),
                kind, cumulative,
                rs.getTimestamp("created_at").toInstant(), read == null ? null : read.toInstant(),
                Venue.valueOf(rs.getString("venue")), Side.valueOf(rs.getString("side")), average, remaining);
    };

    private final JdbcTemplate db;

    public JdbcLiveInbox(DataSource source) {
        db = new JdbcTemplate(source);
    }

    public static void append(JdbcTemplate db, UUID order, Kind kind, long cumulative) {
        // Identity values alone do not follow commit order. Serialize allocation for this
        // account until the caller's ledger transaction commits so reconnect cursors cannot skip a row.
        db.queryForObject("SELECT pg_advisory_xact_lock(-account_id) FROM live_orders WHERE id=?",
                (rs, i) -> true, order);
        db.update("""
                INSERT INTO live_order_alerts(order_id, kind, cumulative) VALUES (?, ?, ?)
                ON CONFLICT (order_id, kind, cumulative) DO NOTHING
                """, order, kind.name(), cumulative);
    }

    public List<Notice> list(long userId, BrokerAccount account) {
        return db.query(SELECT + " ORDER BY a.id DESC", NOTICE, userId, account.id());
    }

    public List<Notice> latest(long userId, BrokerAccount account, Long before) {
        if (before == null)
            return db.query(SELECT + " ORDER BY a.id DESC LIMIT 100", NOTICE, userId, account.id());
        return db.query(SELECT + " AND a.id < ? ORDER BY a.id DESC LIMIT 100",
                NOTICE, userId, account.id(), before);
    }

    public List<Notice> after(long userId, BrokerAccount account, long cursor) {
        return db.query(SELECT + " AND a.id > ? ORDER BY a.id LIMIT 100",
                NOTICE, userId, account.id(), cursor);
    }

    public boolean read(long userId, BrokerAccount account, long id) {
        return db.update("""
                UPDATE live_order_alerts a SET read_at=coalesce(a.read_at, clock_timestamp())
                FROM live_orders o WHERE a.order_id=o.id AND o.user_id=? AND o.account_id=? AND a.id=?
                """, userId, account.id(), id) == 1;
    }
}
