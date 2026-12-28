package com.stock.api.order.persistence;

import com.stock.api.order.execution.ExecutionRecovery.Kind;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** Only use with the authenticated user and an account resolved on the server. */
public final class JdbcLiveInbox {
    public record Notice(long id, UUID orderId, String symbol, Kind kind, long cumulative,
                         Instant createdAt, Instant readAt) {}

    private final JdbcTemplate db;

    public JdbcLiveInbox(DataSource source) {
        db = new JdbcTemplate(source);
    }

    public static void append(JdbcTemplate db, UUID order, Kind kind, long cumulative) {
        db.update("""
                INSERT INTO live_order_alerts(order_id, kind, cumulative) VALUES (?, ?, ?)
                ON CONFLICT (order_id, kind, cumulative) DO NOTHING
                """, order, kind.name(), cumulative);
    }

    public List<Notice> list(long userId, BrokerAccount account) {
        return db.query("""
                SELECT a.*, o.symbol FROM live_order_alerts a JOIN live_orders o ON o.id=a.order_id
                WHERE o.user_id=? AND o.account_id=? ORDER BY a.id DESC
                """, (rs, i) -> {
            var read = rs.getTimestamp("read_at");
            return new Notice(rs.getLong("id"), rs.getObject("order_id", UUID.class), rs.getString("symbol"),
                    Kind.valueOf(rs.getString("kind")), rs.getLong("cumulative"),
                    rs.getTimestamp("created_at").toInstant(), read == null ? null : read.toInstant());
        }, userId, account.id());
    }

    public boolean read(long userId, BrokerAccount account, long id) {
        return db.update("""
                UPDATE live_order_alerts a SET read_at=coalesce(a.read_at, clock_timestamp())
                FROM live_orders o WHERE a.order_id=o.id AND o.user_id=? AND o.account_id=? AND a.id=?
                """, userId, account.id(), id) == 1;
    }
}
