package com.stock.api.order.execution;

import com.stock.api.order.persistence.JdbcLiveInbox;
import com.stock.api.order.guard.JdbcLiveActions;
import com.stock.api.order.guard.JdbcLiveActions.Entry;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.execution.ExecutionRecovery.Alert;
import com.stock.api.order.execution.ExecutionRecovery.EventKey;
import com.stock.api.order.execution.ExecutionRecovery.Kind;
import com.stock.api.order.execution.ExecutionRecovery.Report;
import com.stock.api.order.execution.ExecutionRecovery.Review;
import com.stock.api.order.execution.ExecutionRecovery.ReviewReason;
import com.stock.api.order.execution.KisExecutions.*;
import com.stock.api.order.port.OrderGateway.Side;
import com.stock.api.order.port.OrderGateway.State;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalTime;
import java.util.*;

/** The live journal owns order identity. Neither WebSocket notices nor lookups can create orders. */
final class JdbcExecutionLedger {
    private record Mapping(UUID key, Order order, Long limit, boolean cancel, State state, String venue,
                           UUID parent, Long canceledBefore) {}
    private record Pending(UUID order, long sequence) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Scope scope;
    private final JdbcLiveActions journal;
    private static final String MAPPINGS = """
            SELECT id, symbol, side, quantity, limit_price, venue, broker_branch, broker_order_no, state, action_kind,
                   original_id, parent_canceled_before,
                   (SELECT p.broker_order_no FROM live_orders p WHERE p.id=live_orders.original_id) AS original_no
              FROM live_orders WHERE account_id = ? AND trading_day = ?
               AND broker_branch IS NOT NULL AND broker_order_no IS NOT NULL
               AND state IN ('OPEN', 'PARTIALLY_FILLED', 'FILLED', 'CANCELED', 'REJECTED')
            """;

    VerifiedCancellations cancellations(List<JsonNode> rows) {
        return VerifiedCancellations.resolve(db, scope.account().id(), scope.day(), rows);
    }

    JdbcExecutionLedger(DataSource database, Scope scope) {
        this.scope = scope;
        db = new JdbcTemplate(database);
        journal = new JdbcLiveActions(database);
        tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        // Commit progress before publishing, even if called from another application transaction.
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private Mapping mapping(ResultSet rs, int index) throws SQLException {
        var id = new Id(scope, rs.getString("broker_branch"), rs.getString("broker_order_no"));
        var order = new Order(id, Optional.ofNullable(rs.getString("original_no")), rs.getString("symbol"),
                Side.valueOf(rs.getString("side")), rs.getLong("quantity"));
        return new Mapping(rs.getObject("id", UUID.class), order, rs.getObject("limit_price", Long.class),
                "CANCEL".equals(rs.getString("action_kind")), State.valueOf(rs.getString("state")), rs.getString("venue"),
                rs.getObject("original_id", UUID.class), rs.getObject("parent_canceled_before", Long.class));
    }

    static final class Unmapped extends IllegalArgumentException {
        Unmapped() { super("No confirmed order mapping"); }
    }

    private Mapping require(Order order) {
        var id = order.id();
        if (!scope.equals(id.scope())) throw new IllegalArgumentException("Invalid tracking scope");
        var found = db.query(MAPPINGS + " AND broker_branch = ? AND broker_order_no = ? FOR UPDATE",
                this::mapping, scope.account().id(), scope.day(), id.branch(), id.number());
        if (found.isEmpty()) throw new Unmapped();
        if (found.size() != 1 || !found.getFirst().order().equals(order))
            throw new IllegalArgumentException("Unmapped or conflicting live order");
        return found.getFirst();
    }

    void verify(Order order) {
        tx.executeWithoutResult(status -> require(order));
    }

    private static boolean valid(Notice notice, boolean cancel, Long limit) {
        if (notice.time().getNano() != 0) return false;
        if (notice.event() != Event.FILL) return true;
        // A market risk estimate is never an execution price constraint.
        return !cancel && (limit == null || (notice.order().side() == Side.BUY
                ? notice.price() <= limit : notice.price() >= limit));
    }

    private void store(UUID key, Notice notice) {
        db.update("""
                INSERT INTO live_execution_notices(order_id, receipt_code, event_type, notice_time, quantity, price)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, key, notice.receiptCode(), notice.event().name(), notice.time(),
                notice.quantity(), notice.event() == Event.FILL ? notice.price() : null);
    }

    void record(Notice notice) {
        tx.executeWithoutResult(status -> {
            var mapped = require(notice.order());
            if (!valid(notice, mapped.cancel(), mapped.limit())) throw new IllegalArgumentException("Invalid execution notice");
            store(mapped.key(), notice);
        });
    }

    private record Target(UUID key, State state, boolean bound, boolean cancel, Long limit) {}

    /** Only a confirmed mapping can trigger a daily refresh. Never derive a receipt from a notice. */
    boolean recordAuthenticated(Notice notice) {
        var order = notice.order();
        var ref = order.id();
        if (!scope.equals(ref.scope()) || ref.branch().length() != 5 || ref.branch().equals("00000")
                || ref.number().length() != 10) throw new Unmapped();
        return tx.execute(status -> {
            // Serialize with receipt binding and recovery. A waiting SELECT rechecks the updated row.
            var targets = db.query("""
                    SELECT id, state, broker_order_no, action_kind, limit_price FROM live_orders
                    WHERE account_id=? AND trading_day=? AND symbol=? AND side=? AND quantity=?
                      AND (SELECT p.broker_order_no FROM live_orders p WHERE p.id=live_orders.original_id)
                          IS NOT DISTINCT FROM ?
                      AND ((broker_branch=? AND broker_order_no=? AND state <> 'DRAFT')
                        OR (broker_order_no IS NULL AND state IN ('SUBMITTING','UNKNOWN')))
                    ORDER BY id FOR UPDATE
                    """, (rs, i) -> new Target(rs.getObject("id", UUID.class), State.valueOf(rs.getString("state")),
                    rs.getString("broker_order_no") != null, "CANCEL".equals(rs.getString("action_kind")),
                    rs.getObject("limit_price", Long.class)), scope.account().id(), scope.day(), order.symbol(),
                    order.side().name(), order.quantity(), order.original().orElse(null), ref.branch(), ref.number());
            for (var target : targets) {
                if (!target.bound()) continue;
                if (!valid(notice, target.cancel(), target.limit())) throw new IllegalArgumentException("Invalid execution notice");
                store(target.key(), notice);
                return target.state().confirmed();
            }

            // Several identical submissions can be in flight. Keep each observation separate from
            // confirmed evidence until the broker response identifies the right candidate.
            boolean staged = false;
            for (var target : targets) {
                if (!valid(notice, target.cancel(), target.limit())) continue;
                db.update("""
                        INSERT INTO live_pending_notices(candidate_id, broker_branch, broker_order_no,
                            receipt_code, event_type, notice_time, quantity, price)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                        """, target.key(), ref.branch(), ref.number(), notice.receiptCode(), notice.event().name(),
                        notice.time(), notice.quantity(), notice.event() == Event.FILL ? notice.price() : null);
                staged = true;
            }
            if (!staged) throw new Unmapped();
            return false;
        });
    }

    // A later lookup supersedes an earlier response, even across JVMs. The broker call is outside both transactions.
    long beginRecovery(Entry entry, Runnable checkLease) {
        if (!scope.account().equals(entry.command().key().account()) || !scope.day().equals(entry.command().tradingDay())
                || entry.state() != State.UNKNOWN && entry.state() != State.SUBMITTING)
            throw new IllegalStateException("Invalid recovery scope");
        return tx.execute(status -> {
            checkLease.run();
            if (!entry.equals(lockRecovery(entry))) throw new IllegalStateException("Order changed");
            return db.queryForObject("""
                    INSERT INTO live_order_events(order_id,event_type) VALUES (?, 'RECOVERY_STARTED') RETURNING id
                    """, Long.class, entry.id());
        });
    }

    private Entry lockRecovery(Entry entry) {
        var locked = db.queryForList("""
                SELECT o.id FROM live_orders o
                JOIN broker_accounts a ON a.id=o.account_id AND a.user_id=o.user_id
                JOIN broker_account_credentials c ON c.broker_account_id=a.id
                WHERE o.id=? AND o.user_id=? AND o.account_id=? AND o.trading_day=?
                  AND a.broker='KIS' AND NOT a.is_mock AND a.disconnected_at IS NULL
                FOR UPDATE OF o FOR SHARE OF a,c
                """, UUID.class, entry.id(), entry.userId(), scope.account().id(), scope.day());
        if (locked.isEmpty()) throw new SecurityException("Recovery unavailable");
        return journal.find(entry.userId(), entry.id()).orElseThrow();
    }

    Review recover(Entry entry, long token, Map<Id, Snapshot> rows, Runnable authorize, Runnable checkLease) {
        return tx.execute(status -> {
            checkLease.run();
            var current = lockRecovery(entry);
            authorize.run();
            if (current.state().confirmed()) return new Review(current.state(), null);
            if (!entry.equals(current) || token != db.queryForObject("""
                    SELECT max(id) FROM live_order_events WHERE order_id=? AND event_type='RECOVERY_STARTED'
                    """, Long.class, entry.id())) throw new IllegalStateException("Superseded lookup");

            var ref = entry.reference();
            if (ref == null) {
                boolean notice = db.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM live_pending_notices WHERE candidate_id=?
                                       UNION ALL SELECT 1 FROM live_execution_notices WHERE order_id=?)
                        """, Boolean.class, entry.id(), entry.id());
                if (notice) return unresolved(entry, ReviewReason.PENDING_NOTICE);
                // A same-side order may have been placed outside this service. Never bind by similarity.
                boolean candidate = rows.values().stream().map(Snapshot::order)
                        .anyMatch(o -> o.symbol().equals(entry.symbol()) && o.side() == entry.side());
                return unresolved(entry, candidate ? ReviewReason.BROKER_CANDIDATE : ReviewReason.NO_MATCH);
            }
            var id = new Id(scope, ref.branch(), ref.orderNumber());
            var order = new Order(id, Optional.ofNullable(entry.originalReference()).map(r -> r.orderNumber()),
                    entry.symbol(), entry.side(), entry.command().quantity());
            var row = rows.get(id);
            if (row == null || !row.order().equals(order) || !entry.command().venue().name().equals(row.exchange())) return unresolved(entry);
            // Check the locked order's notices first. confirmParent can advance the parent and publish an alert.
            var mapped = new Mapping(entry.id(), order, null, entry.command() instanceof KisOrder.Cancel, entry.state(), entry.command().venue().name(), null, null);
            var history = read(mapped);
            var result = ExecutionReconciler.restore(history).accept(row);
            if (result.change() != ExecutionReconciler.Change.FIRST || !supportsRecovery(result, history))
                return unresolved(entry);
            if (entry.command() instanceof KisOrder.Change change && !confirmParent(entry, change, row, rows))
                return unresolved(entry);

            append(mapped, row, ExecutionRecovery.alertFor(row, 0));
            db.update("INSERT INTO live_order_events(order_id,event_type) VALUES (?,?)",
                    entry.id(), "RECOVERED_" + row.state());
            return new Review(row.state(), null);
        });
    }

    private Review unresolved(Entry entry) {
        return unresolved(entry, ReviewReason.RECEIPT_MISMATCH);
    }

    private Review unresolved(Entry entry, ReviewReason reason) {
        if (entry.state() == State.SUBMITTING)
            db.update("UPDATE live_orders SET state='UNKNOWN' WHERE id=?", entry.id());
        db.update("INSERT INTO live_order_events(order_id,event_type) VALUES (?, 'MANUAL_REVIEW')", entry.id());
        return new Review(State.UNKNOWN, reason);
    }

    private static boolean supportsRecovery(ExecutionReconciler.Result result, ExecutionReconciler.History history) {
        return switch (result.coverage()) {
            case MATCHED, POSSIBLE_MISSING_NOTICE -> true;
            // A change confirmation describes no quantity. The daily rows and pre-dispatch
            // baseline still have to prove the change. Never waive an unknown or conflicting notice.
            case UNRESOLVED -> history.order().original().isPresent()
                    && result.confirmed().filter(row -> row.rejected() == 0).isPresent()
                    && history.notices().stream().anyMatch(n -> n.event() == Event.CONFIRMED)
                    && history.notices().stream().noneMatch(n -> n.event() == Event.UNKNOWN);
            case CONFLICT, NOTICE_AHEAD, AWAITING_DAILY -> false;
        };
    }

    private boolean confirmParent(Entry entry, KisOrder.Change change, Snapshot child, Map<Id, Snapshot> rows) {
        var ref = entry.originalReference();
        var parent = rows.get(new Id(scope, ref.branch(), ref.orderNumber()));
        if (parent == null || parent.rejected() > 0 || child.order().id().number().equals(ref.orderNumber())) return false;
        var mapped = require(parent.order());
        var local = journal.find(entry.userId(), change.original()).orElseThrow();
        if (!mapped.venue().equals(parent.exchange()) || !mapped.venue().equals(child.exchange())
                || mapped.cancel() || !mapped.key().equals(local.id()) || !ref.equals(local.reference())) return false;
        if (child.rejected() == 0) {
            // The parent may have advanced independently after dispatch. Never infer the baseline at recovery.
            Long before = db.queryForObject("""
                    SELECT parent_canceled_before FROM live_orders WHERE id=? AND original_id=?
                    """, Long.class, entry.id(), mapped.key());
            if (before == null || parent.canceled() - before < change.quantity()
                    || change instanceof KisOrder.Cancel && child.canceled() != change.quantity()) return false;
        }
        var history = read(mapped);
        var result = ExecutionReconciler.restore(history).accept(parent);
        if (!supportsRecovery(result, history)) return false;
        switch (result.change()) {
            case FIRST, ADVANCED -> append(mapped, parent, ExecutionRecovery.alertFor(parent,
                    history.confirmed() == null ? 0 : history.confirmed().filled()));
            case DUPLICATE -> { }
            default -> { return false; }
        }
        return true;
    }

    Report reconcile(Map<Id, Snapshot> rows, Runnable checkLease) {
        return tx.execute(status -> {
            // Fence the write in the same transaction, even after a pause following the HTTP response.
            checkLease.run();
            // Lock before reading the latest snapshot. A second worker must see the first worker's commit.
            var mapped = db.query(MAPPINGS + " ORDER BY id FOR UPDATE", this::mapping, scope.account().id(), scope.day());
            var missing = new HashSet<Id>();
            var index = new HashMap<Id, Mapping>();
            var byKey = new HashMap<UUID, Mapping>();
            for (var item : mapped) {
                var id = item.order().id();
                index.put(id, item);
                byKey.put(item.key(), item);
                var row = rows.get(id);
                if (row == null) missing.add(id);
                else if (!item.venue().equals(row.exchange()) || !item.order().equals(row.order()) || item.cancel() && row.filled() > 0)
                    throw new IllegalStateException("Conflicting daily lookup");
            }
            if (!missing.isEmpty()) return new Report(Map.of(), Set.copyOf(missing));

            var results = new LinkedHashMap<Id, ExecutionReconciler.Result>();
            var confirmations = new ArrayList<Mapping>();
            for (var row : rows.values()) {
                Id id = row.order().id();
                var item = index.get(id);
                if (item == null) continue; // Other trades made directly at the broker.
                var history = read(item);
                var result = ExecutionReconciler.restore(history).accept(row);
                results.put(id, result);
                if (item.cancel() && item.canceledBefore() != null && result.current()
                        && result.coverage() == ExecutionReconciler.Coverage.UNRESOLVED
                        && row.canceled() == item.order().quantity() && supportsRecovery(result, history))
                    confirmations.add(item);
                switch (result.change()) {
                    case FIRST, ADVANCED -> {
                        long previous = history.confirmed() == null ? 0 : history.confirmed().filled();
                        append(item, row, ExecutionRecovery.alertFor(row, previous));
                    }
                    default -> { }
                }
            }
            // A cancellation acknowledgement has no quantity. Only resolve it after BOTH rows
            // were checked against the same complete day, independently of page/arrival order.
            for (var child : confirmations) {
                var parent = byKey.get(child.parent());
                if (parent == null || parent.cancel() || !parent.venue().equals(child.venue())) continue;
                var source = results.get(parent.order().id());
                if (!source.complete() || source.confirmed().orElseThrow().canceled() - child.canceledBefore()
                        < child.order().quantity()) continue;
                results.computeIfPresent(child.order().id(), (id, r) -> new ExecutionReconciler.Result(
                        r.change(), ExecutionReconciler.Coverage.MATCHED, r.confirmed()));
            }
            return new Report(Map.copyOf(results), Set.of());
        });
    }

    private ExecutionReconciler.History read(Mapping item) {
        var latest = db.query("""
                SELECT filled, remaining, canceled, rejected, filled_amount_krw FROM live_executions
                WHERE order_id = ? ORDER BY sequence_no DESC LIMIT 1
                """, (rs, i) -> new Snapshot(item.order(), rs.getLong("filled"), rs.getLong("remaining"),
                rs.getLong("canceled"), rs.getLong("rejected"), item.venue(), rs.getObject("filled_amount_krw", Long.class)), item.key());
        var confirmed = latest.isEmpty() ? null : latest.getFirst();
        boolean consistent = switch (item.state()) {
            case SUBMITTING, UNKNOWN -> confirmed == null;
            default -> item.state() == (confirmed == null ? State.OPEN : confirmed.state());
        };
        if (!consistent) throw new IllegalStateException("Live order and execution ledger disagree");
        var notices = db.query("""
                SELECT receipt_code, event_type, notice_time, quantity, price FROM live_execution_notices
                WHERE order_id = ? ORDER BY sequence_no
                """, (rs, i) -> new Notice(item.order(), rs.getString("receipt_code"),
                Event.valueOf(rs.getString("event_type")), rs.getObject("notice_time", LocalTime.class),
                rs.getLong("quantity"), rs.getLong("price")), item.key());
        return new ExecutionReconciler.History(item.order(), confirmed, notices);
    }

    private void append(Mapping item, Snapshot row, Alert alert) {
        db.update("""
                INSERT INTO live_executions(order_id, filled, remaining, canceled, rejected, state, alert_kind, filled_amount_krw)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, item.key(), row.filled(), row.remaining(), row.canceled(), row.rejected(),
                row.state().name(), alert == null ? null : alert.key().kind().name(), row.filledAmountKrw());
        if (db.update("UPDATE live_orders SET state = ? WHERE id = ? AND state = ?",
                row.state().name(), item.key(), item.state().name()) != 1)
            throw new IllegalStateException("Live order changed during reconciliation");
        if (alert != null) JdbcLiveInbox.append(db, item.key(), alert.key().kind(), alert.key().cumulative());
    }

    /** One synchronous delivery transaction per key. Failed keys block later alerts only for that order. */
    void publishPending(ApplicationEventPublisher events) {
        var pending = db.query("""
                SELECT e.order_id, e.sequence_no FROM live_executions e JOIN live_orders o ON o.id = e.order_id
                WHERE o.account_id = ? AND o.trading_day = ? AND e.alert_kind IS NOT NULL AND e.delivered_at IS NULL
                ORDER BY e.sequence_no
                """, (rs, i) -> new Pending(rs.getObject(1, UUID.class), rs.getLong(2)),
                scope.account().id(), scope.day());
        var failed = new HashSet<UUID>();
        for (var key : pending) {
            if (failed.contains(key.order())) continue;
            boolean delivered = tx.execute(status -> {
                var locked = db.query("""
                        SELECT o.broker_branch, o.broker_order_no, o.symbol, e.alert_kind, e.filled, e.rejected,
                               e.state, e.remaining
                        FROM live_executions e JOIN live_orders o ON o.id = e.order_id
                        WHERE e.order_id = ? AND e.sequence_no = ? AND o.account_id = ? AND o.trading_day = ?
                          AND e.delivered_at IS NULL AND e.alert_kind IS NOT NULL
                          AND NOT EXISTS (SELECT 1 FROM live_executions prior
                              WHERE prior.order_id = e.order_id AND prior.sequence_no < e.sequence_no
                                AND prior.delivered_at IS NULL AND prior.alert_kind IS NOT NULL)
                        FOR UPDATE OF e SKIP LOCKED
                        """, (rs, i) -> {
                    var id = new Id(scope, rs.getString("broker_branch"), rs.getString("broker_order_no"));
                    var kind = Kind.valueOf(rs.getString("alert_kind"));
                    var event = new EventKey(id, kind, rs.getLong(kind == Kind.FILL ? "filled" : "rejected"));
                    return new Alert(event, rs.getString("symbol"), State.valueOf(rs.getString("state")),
                            rs.getLong("remaining"));
                }, key.order(), key.sequence(), scope.account().id(), scope.day());
                if (locked.isEmpty()) return true;
                try {
                    events.publishEvent(locked.getFirst());
                } catch (RuntimeException failure) {
                    status.setRollbackOnly();
                    return false;
                }
                db.update("UPDATE live_executions SET delivered_at = clock_timestamp() WHERE order_id = ? AND sequence_no = ?",
                        key.order(), key.sequence());
                return true;
            });
            if (!delivered) failed.add(key.order());
        }
        if (!failed.isEmpty()) throw new IllegalStateException("Execution delivery pending");
    }
}
