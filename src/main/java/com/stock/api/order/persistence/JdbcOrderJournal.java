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

    @Override public Optional<Entry> existing(Key key) {
        if (!(key.account() instanceof VirtualAccount account)) throw new IllegalArgumentException("Virtual only");
        return tx.execute(status -> db.query("""
                SELECT id FROM virtual_orders WHERE account_id=? AND client_order_id=?
                """, (rs, i) -> rs.getObject(1, UUID.class), account.id(), key.clientOrderId())
                .stream().findFirst().map(this::load));
    }

    @Override public Entry create(OrderDraft draft) {
        Entry result = tx.execute(status -> {
            var o = draft.order();
            var account = (VirtualAccount) o.key().account();
            int added = db.update("""
                    INSERT INTO virtual_orders(id,user_id,account_id,client_order_id,symbol,trading_day,side,
                        limit_price,quantity,expires_at,projected_weight_percent,state) VALUES (?,?,?,?,?,?,?,?,?,?,?,'DRAFT')
                    ON CONFLICT (account_id,client_order_id) DO NOTHING
                    """, draft.id(), draft.userId(), account.id(), o.key().clientOrderId(), o.symbol(),
                    o.tradingDay(), o.side().name(), o.limitPrice(), o.quantity(), Timestamp.from(draft.expiresAt()),
                    draft.projectedWeightPercent());
            if (added == 1) event(draft.id(), "DRAFT");
            UUID id = db.queryForObject("""
                    SELECT id FROM virtual_orders WHERE account_id=? AND client_order_id=?
                    """, UUID.class, account.id(), o.key().clientOrderId());
            var existing = load(id);
            existing.draft().checkOwner(draft.userId(), account);
            if (!existing.draft().order().equals(o)) failure(id, CheckFailure.KEY_CONFLICT);
            return existing;
        });
        // Commit the conflict event before returning the error to the caller.
        if (!result.draft().order().equals(draft.order())) throw new IllegalStateException("clientOrderId conflict");
        return result;
    }

    @Override public Entry get(UUID id) { return tx.execute(status -> load(id)); }

    @Override public List<StatusEvent> events(UUID id) {
        return db.query("""
                SELECT row_number() OVER (ORDER BY id), event_type, recorded_at, reason_code
                FROM virtual_order_events
                WHERE order_id=? AND event_type IN
                    ('UNKNOWN','OPEN','PARTIALLY_FILLED','FILLED','CANCELED','REJECTED')
                ORDER BY id
                """, (rs, row) -> new StatusEvent(rs.getLong(1), State.valueOf(rs.getString(2)),
                rs.getTimestamp(3).toInstant(), rs.getString(4) == null ? null : Rejection.valueOf(rs.getString(4))), id);
    }

    private Entry load(UUID id) {
        return db.query("SELECT * FROM virtual_orders WHERE id=? FOR UPDATE", (rs, i) -> {
            var account = new VirtualAccount(rs.getObject("account_id", UUID.class));
            var key = new Key(account, rs.getObject("client_order_id", UUID.class));
            var order = new LimitOrder(key, rs.getString("symbol"), rs.getObject("trading_day", LocalDate.class),
                    Side.valueOf(rs.getString("side")), rs.getLong("limit_price"), rs.getLong("quantity"));
            var draft = new OrderDraft(id, rs.getLong("user_id"), order, rs.getTimestamp("expires_at").toInstant(),
                    rs.getBigDecimal("projected_weight_percent"));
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
        event(id, name, null);
    }

    private void event(UUID id, String name, String reason) {
        db.update("INSERT INTO virtual_order_events(order_id,event_type,reason_code) VALUES (?,?,?)", id, name, reason);
    }

    private void failure(UUID id, CheckFailure reason) {
        event(id, "CHECK_FAILED", reason.name());
    }

    @Override public void checkFailed(UUID id, CheckFailure reason) {
        tx.executeWithoutResult(status -> failure(id, reason));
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

    @Override public Optional<Long> beginCancel(UUID id) {
        return tx.execute(status -> {
            int rows = db.update("""
                    UPDATE virtual_orders SET cancel_pending=true
                    WHERE id=? AND NOT cancel_pending AND state IN ('OPEN','PARTIALLY_FILLED')
                    """, id);
            if (rows == 0) return Optional.empty();
            return Optional.of(db.queryForObject("""
                    INSERT INTO virtual_order_events(order_id,event_type) VALUES (?, 'CANCEL_PENDING') RETURNING id
                    """, Long.class, id));
        });
    }

    // If the sender crashes before reporting a timeout, allow recovery after the mock HTTP
    // deadline (3 s) plus grace. Both timestamps use the database clock.
    private record Attempt(long id, boolean recoverable) {}
    private Optional<Attempt> lastCancel(UUID id) {
        return db.query("""
                SELECT id, event_type='CANCEL_UNKNOWN' OR recorded_at <= clock_timestamp() - interval '5 seconds'
                FROM virtual_order_events
                WHERE order_id=? AND event_type IN ('CANCEL_PENDING','CANCEL_UNKNOWN')
                ORDER BY id DESC LIMIT 1
                """, (rs, n) -> new Attempt(rs.getLong(1), rs.getBoolean(2)), id).stream().findFirst();
    }

    @Override public void cancelUnknown(UUID id, long attempt) {
        tx.executeWithoutResult(status -> {
            if (load(id).cancelPending() && lastCancel(id).filter(a -> a.id() == attempt).isPresent())
                event(id, "CANCEL_UNKNOWN");
        });
    }

    @Override public Optional<Long> recoverableCancel(UUID id) {
        return lastCancel(id).filter(Attempt::recoverable).map(Attempt::id);
    }

    @Override public Entry record(UUID id, Receipt snapshot, Optional<Long> lookupAttempt) {
        return tx.execute(status -> {
            var old = load(id);
            if (!old.draft().order().equals(snapshot.order())) throw new IllegalArgumentException("Wrong order");
            boolean retryable = old.cancelPending() && snapshot.remainingQuantity() > 0
                    && lookupAttempt.isPresent() && lookupAttempt.equals(recoverableCancel(id));
            if (old.receipt() != null && !snapshot.advances(old.receipt())) {
                if (!retryable || !snapshot.equals(old.receipt())) return old;
                db.update("UPDATE virtual_orders SET cancel_pending=false WHERE id=?", id);
                event(id, "CANCEL_RETRYABLE");
                return load(id);
            }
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
                    old.cancelPending() && !retryable && snapshot.remainingQuantity() > 0, id);
            event(id, snapshot.state().name(), snapshot.rejection().map(Enum::name).orElse(null));
            if (retryable) event(id, "CANCEL_RETRYABLE");
            return load(id);
        });
    }
}
