package com.stock.api.order.persistence;

import com.stock.api.order.application.OrderDraft;
import com.stock.api.order.application.OrderJournal;
import com.stock.api.order.port.OrderGateway.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Keep the DB claim durable across network failures. No transaction spans a gateway call. */
public final class JdbcOrderJournal implements OrderJournal {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public JdbcOrderJournal(DataSource source) {
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override public Entry create(OrderDraft draft) {
        return tx.execute(status -> {
            var o = draft.order();
            var account = (VirtualAccount) o.key().account();
            int added = db.update("""
                    INSERT INTO virtual_orders(id,user_id,account_id,client_order_id,symbol,trading_day,side,
                        limit_price,quantity,expires_at,state) VALUES (?,?,?,?,?,?,?,?,?,?,'DRAFT')
                    ON CONFLICT (account_id,client_order_id) DO NOTHING
                    """, draft.id(), draft.userId(), account.id(), o.key().clientOrderId(), o.symbol(),
                    o.tradingDay(), o.side().name(), o.limitPrice(), o.quantity(), Timestamp.from(draft.expiresAt()));
            if (added == 1) event(draft.id(), "DRAFT");
            UUID id = db.queryForObject("""
                    SELECT id FROM virtual_orders WHERE account_id=? AND client_order_id=?
                    """, UUID.class, account.id(), o.key().clientOrderId());
            var existing = load(id);
            existing.draft().checkOwner(draft.userId(), account);
            if (!existing.draft().order().equals(o)) throw new IllegalStateException("clientOrderId conflict");
            return existing;
        });
    }

    @Override public Entry get(UUID id) { return tx.execute(status -> load(id)); }

    private Entry load(UUID id) {
        return db.query("SELECT * FROM virtual_orders WHERE id=? FOR UPDATE", (rs, i) -> {
            var account = new VirtualAccount(rs.getObject("account_id", UUID.class));
            var key = new Key(account, rs.getObject("client_order_id", UUID.class));
            var order = new LimitOrder(key, rs.getString("symbol"), rs.getObject("trading_day", LocalDate.class),
                    Side.valueOf(rs.getString("side")), rs.getLong("limit_price"), rs.getLong("quantity"));
            var draft = new OrderDraft(id, rs.getLong("user_id"), order, rs.getTimestamp("expires_at").toInstant());
            var state = State.valueOf(rs.getString("state"));
            Receipt receipt = null;
            if (state.confirmed()) {
                var executions = db.query("""
                        SELECT execution_id,price,quantity,traded_at FROM virtual_executions
                        WHERE order_id=? ORDER BY sequence_no
                        """, (row, n) -> new Execution(row.getString(1),
                        new Fill(row.getLong(2), row.getLong(3), Instant.parse(row.getString(4)))), id);
                // Exact ISO instants preserve sub-microsecond precision for snapshot comparisons.
                receipt = new Receipt(order, Instant.parse(rs.getString("received_at")), state, executions,
                        Optional.ofNullable(rs.getString("rejection")).map(Rejection::valueOf));
            }
            return new Entry(draft, state, receipt, rs.getBoolean("cancel_pending"));
        }, id).stream().findFirst().orElseThrow();
    }

    private void event(UUID id, String name) {
        db.update("INSERT INTO virtual_order_events(order_id,event_type) VALUES (?,?)", id, name);
    }

    @Override public boolean claim(UUID id, Instant now) {
        return tx.execute(status -> {
            int rows = db.update("""
                    UPDATE virtual_orders SET state='SUBMITTING'
                    WHERE id=? AND state='DRAFT' AND expires_at > ?
                    """, id, Timestamp.from(now));
            if (rows == 1) event(id, "SUBMITTING");
            return rows == 1;
        });
    }

    @Override public void unknown(UUID id) {
        tx.executeWithoutResult(status -> {
            if (db.update("UPDATE virtual_orders SET state='UNKNOWN' WHERE id=? AND state='SUBMITTING'", id) == 1)
                event(id, "UNKNOWN");
        });
    }

    @Override public boolean beginCancel(UUID id) {
        return tx.execute(status -> {
            int rows = db.update("""
                    UPDATE virtual_orders SET cancel_pending=true
                    WHERE id=? AND NOT cancel_pending AND state IN ('OPEN','PARTIALLY_FILLED')
                    """, id);
            if (rows == 1) event(id, "CANCEL_PENDING");
            return rows == 1;
        });
    }

    @Override public Entry record(UUID id, Receipt snapshot) {
        return tx.execute(status -> {
            var old = load(id);
            if (!old.draft().order().equals(snapshot.order())) throw new IllegalArgumentException("Wrong order");
            if (old.receipt() != null && !snapshot.advances(old.receipt())) return old;
            if (!old.state().canTransitionTo(snapshot.state())) throw new IllegalStateException("Invalid transition");
            int start = old.receipt() == null ? 0 : old.receipt().executions().size();
            for (int i = start; i < snapshot.executions().size(); i++) {
                var execution = snapshot.executions().get(i);
                var fill = execution.fill();
                db.update("""
                        INSERT INTO virtual_executions(order_id,execution_id,sequence_no,price,quantity,traded_at)
                        VALUES (?,?,?,?,?,?)
                        """, id, execution.executionId(), i, fill.price(), fill.quantity(), fill.tradedAt().toString());
            }
            db.update("""
                    UPDATE virtual_orders SET state=?,received_at=?,rejection=?,cancel_pending=? WHERE id=?
                    """, snapshot.state().name(), snapshot.receivedAt().toString(),
                    snapshot.rejection().map(Enum::name).orElse(null),
                    old.cancelPending() && snapshot.remainingQuantity() > 0, id);
            event(id, snapshot.state().name());
            return load(id);
        });
    }
}
