package com.stock.api.order.execution;

import com.stock.api.order.execution.KisExecutions.Id;
import com.stock.api.order.execution.KisExecutions.Notice;
import com.stock.api.order.execution.KisExecutions.Order;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.execution.KisExecutions.Snapshot;
import com.stock.api.order.port.OrderGateway.State;
import com.stock.api.order.guard.JdbcLiveActions.Entry;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One authorized account and trading day. Run on a serial worker, never the socket reader.
 * No live transport is registered. Call refresh on reconnect and periodically for silent gaps.
 */
public final class ExecutionRecovery implements AutoCloseable {
    @FunctionalInterface
    public interface DailyLookup {
        Page fetch(Scope scope, Cursor cursor);
    }

    public record Cursor(String trCont, String fk100, String nk100) {
        @Override public String toString() { return "Cursor[redacted]"; }
    }

    public record Page(Scope scope, String trCont, String json) {
        @Override public String toString() { return "Page[redacted]"; }
    }

    /** Consumers deduplicate by order, kind and cumulative quantity, including after a restart. */
    public enum Kind { FILL, REJECTION }
    public record EventKey(Id order, Kind kind, long cumulative) {}
    public record Alert(EventKey key, String symbol, State state, long remaining) {}

    /** Missing tracked orders defer this entire batch. Retry from page one, never infer cancellation. */
    public record Report(Map<Id, ExecutionReconciler.Result> results, Set<Id> missing) {
        /** Missing private notices are expected during fallback. Missing daily rows are not. */
        public boolean complete() {
            return missing.isEmpty() && results.values().stream().allMatch(ExecutionReconciler.Result::complete);
        }

        public String diagnostic() {
            if (!missing.isEmpty()) return "MISSING_ORDER";
            return results.values().stream().filter(r -> !r.complete())
                    .map(r -> r.change().name() + "_" + r.coverage().name()).sorted().findFirst().orElse("OK");
        }
    }

    private static final int MAX_PAGES = 100;
    private final Scope scope;
    private final ObjectMapper mapper;
    private final DailyLookup lookup;
    private final ApplicationEventPublisher events;
    private final Map<Id, Order> orders = new HashMap<>();
    private final Map<Id, ExecutionReconciler> books = new HashMap<>();
    private final Map<Id, Long> filled = new HashMap<>();
    private final ArrayDeque<Alert> pending = new ArrayDeque<>();
    private RecoveryFile file;
    private JdbcExecutionLedger ledger;
    private boolean refreshing;
    private boolean stopped;

    /** In-memory only. Use open for restart recovery. */

    public ExecutionRecovery(Scope scope, ObjectMapper mapper, DailyLookup lookup, ApplicationEventPublisher events) {
        this.scope = Objects.requireNonNull(scope);
        this.mapper = Objects.requireNonNull(mapper);
        this.lookup = Objects.requireNonNull(lookup);
        this.events = Objects.requireNonNull(events);
    }

    /**
     * Bind only after authorizing the account for this worker. Each refresh discovers the
     * mapped live orders for this account and day. Broker I/O holds no database connection.
     */
    public static ExecutionRecovery jdbc(Scope scope, ObjectMapper mapper, DailyLookup lookup,
                                         ApplicationEventPublisher events, DataSource database) {
        var recovery = new ExecutionRecovery(scope, mapper, lookup, events);
        recovery.ledger = new JdbcExecutionLedger(database, scope);
        return recovery;
    }

    /**
     * Reauthorize the entire scope and its persisted mappings before opening a private file.
     * Close the old owner before reopening. The file holds both progress and undelivered alerts.
     */
    public static ExecutionRecovery open(Scope scope, ObjectMapper mapper, DailyLookup lookup,
                                         ApplicationEventPublisher events, Path path) throws IOException {
        var recovery = new ExecutionRecovery(scope, mapper, lookup, events);
        recovery.file = new RecoveryFile(path);
        try {
            var data = recovery.file.read(scope);
            for (var history : data.histories()) {
                Id id = history.order().id();
                if (!scope.equals(id.scope()) || recovery.orders.putIfAbsent(id, history.order()) != null)
                    throw new IllegalStateException();
                recovery.books.put(id, ExecutionReconciler.restore(history));
                if (history.confirmed() != null) recovery.filled.put(id, history.confirmed().filled());
            }
            var lastPending = new HashMap<Id, Long>();
            for (var alert : data.pending()) {
                var key = alert.key();
                Id id = key.order();
                var order = recovery.orders.get(id);
                var snapshot = recovery.books.get(id).history().confirmed();
                if (snapshot == null || !order.symbol().equals(alert.symbol())
                        || key.cumulative() <= lastPending.getOrDefault(id, 0L)
                        || alert.remaining() < snapshot.remaining() || alert.remaining() > order.quantity() - key.cumulative())
                    throw new IllegalStateException();
                if (snapshot.state() == State.REJECTED) {
                    if (key.kind() != Kind.REJECTION || key.cumulative() != order.quantity()
                            || alert.state() != State.REJECTED) throw new IllegalStateException();
                } else {
                    State expected = key.cumulative() == order.quantity() ? State.FILLED
                            : alert.remaining() == 0 ? State.CANCELED : State.PARTIALLY_FILLED;
                    if (key.kind() != Kind.FILL || key.cumulative() > snapshot.filled() || alert.state() != expected)
                        throw new IllegalStateException();
                }
                lastPending.put(id, key.cumulative());
                recovery.pending.add(alert);
            }
            return recovery;
        } catch (IOException | RuntimeException invalid) {
            recovery.close();
            throw new IllegalStateException("Cannot restore execution recovery");
        }
    }

    private void save() {
        if (file == null) return;
        try {
            var histories = books.values().stream().map(ExecutionReconciler::history).toList();
            file.save(new RecoveryFile.Checkpoint(1, scope, histories, List.copyOf(pending)));
        } catch (IOException | RuntimeException failure) {
            stopped = true;
            throw new IllegalStateException("Recovery checkpoint failed, close and reopen");
        }
    }

    private void checkReady() {
        if (stopped || refreshing) throw new IllegalStateException("Recovery unavailable");
    }

    @Override public synchronized void close() throws IOException {
        if (refreshing) throw new IllegalStateException("Recovery in progress");
        stopped = true;
        if (file != null) file.close();
    }

    /** Register only server-verified broker mappings. Re-registering never resets the ledger. */
    public synchronized void track(Order order) {
        Id id = order.id();
        checkReady();
        if (!scope.equals(id.scope())) throw new IllegalArgumentException("Invalid tracking scope");
        if (ledger != null) {
            ledger.verify(order);
            return;
        }
        Order previous = orders.putIfAbsent(id, order);
        if (previous != null && !previous.equals(order)) throw new IllegalArgumentException("Order mismatch");
        if (previous == null) {
            books.put(id, new ExecutionReconciler(order));
            save();
        }
    }

    public synchronized Report onNotice(Notice notice) {
        checkReady();
        if (ledger != null) {
            ledger.record(notice);
            return refresh();
        }
        var book = books.get(notice.order().id());
        if (book == null) throw new IllegalArgumentException("Untracked order");
        if (book.accept(notice).change() != ExecutionReconciler.Change.DUPLICATE) save();
        // A retransmission and a second identical trade can look the same.
        return refresh();
    }

    /** A notice can beat the order POST response. No matching by symbol, quantity or price alone. */
    public synchronized boolean recordAuthenticatedNotice(Notice notice) {
        checkReady();
        if (ledger == null) throw new IllegalStateException("Live ledger required");
        return ledger.recordAuthenticated(notice);
    }

    /** Recover one durable submission only. No broker call runs under a database lock. */
    public State recover(Entry entry, Runnable authorize) {
        return review(entry, authorize).state();
    }

    public enum ReviewReason { NO_MATCH, BROKER_CANDIDATE, PENDING_NOTICE, RECEIPT_MISMATCH, CANCEL_RECEIPT_MISSING }
    public record Review(State state, ReviewReason reason) {}

    public Review review(Entry entry, Runnable authorize) {
        return review(entry, authorize, () -> {});
    }

    public synchronized Review review(Entry entry, Runnable authorize, Runnable checkLease) {
        checkReady();
        if (ledger == null) throw new IllegalStateException("Live ledger required");
        refreshing = true;
        try {
            authorize.run();
            long token = ledger.beginRecovery(entry, checkLease);
            var rows = loadCompleteDay(checkLease);
            return ledger.recover(entry, token, rows, authorize, checkLease);
        } finally {
            refreshing = false;
        }
    }

    public Report refresh() {
        return refresh(() -> {});
    }

    public synchronized Report refresh(Runnable checkLease) {
        checkReady();
        refreshing = true;
        try {
            Map<Id, Snapshot> rows;
            try {
                rows = loadCompleteDay(checkLease);
            } catch (RuntimeException failure) {
                // An independent lookup outage should not strand previously committed alerts.
                try {
                    publishPending();
                } catch (RuntimeException delivery) {
                    failure.addSuppressed(delivery);
                }
                throw failure;
            }
            if (ledger != null) {
                var report = ledger.reconcile(rows, checkLease);
                publishPending();
                return report;
            }
            var missing = new HashSet<>(orders.keySet());
            missing.removeAll(rows.keySet());
            if (!missing.isEmpty()) {
                publishPending();
                return new Report(Map.of(), Set.copyOf(missing));
            }

            var results = new LinkedHashMap<Id, ExecutionReconciler.Result>();
            boolean changed = false;
            for (var row : rows.values()) {
                Id id = row.order().id();
                if (!books.containsKey(id)) continue;
                var result = books.get(id).accept(row);
                results.put(id, result);
                switch (result.change()) {
                    case FIRST, ADVANCED -> {
                        var alert = alertFor(row, filled.getOrDefault(id, 0L));
                        if (alert != null) pending.add(alert);
                        filled.put(id, row.filled());
                        changed = true;
                    }
                    default -> { }
                }
            }
            if (changed) save();
            publishPending();
            return new Report(Map.copyOf(results), Set.of());
        } finally {
            refreshing = false;
        }
    }

    /** Retry independently of the broker, including immediately after restart. */
    public synchronized void retryPending() {
        checkReady();
        refreshing = true;
        try {
            publishPending();
        } finally {
            refreshing = false;
        }
    }

    private Map<Id, Snapshot> loadCompleteDay(Runnable checkLease) {
        var daily = new ArrayList<JsonNode>();
        var visited = new HashSet<Cursor>();
        var cursor = new Cursor("", "", "");
        for (int pageNo = 0; pageNo < MAX_PAGES; pageNo++) {
            checkLease.run();
            var page = lookup.fetch(scope, cursor);
            checkLease.run();
            if (page == null || !scope.equals(page.scope()) || page.trCont() == null) throw incomplete();
            var root = KisExecutions.dailyRoot(mapper, page.json());
            var batch = root.path("output1");
            String header = page.trCont().strip();
            if (pageNo > 0 && (header.equals("F") || batch.isEmpty())) throw incomplete();
            if (batch.isEmpty() && (header.equals("M") || header.equals("F"))) throw incomplete();
            batch.forEach(daily::add);
            switch (header) {
                case "", "D", "E" -> { return parseCompleteDay(daily); }
                case "F", "M" -> {
                    var fk = root.path("ctx_area_fk100");
                    var nk = root.path("ctx_area_nk100");
                    if (!fk.isString() || !nk.isString() || fk.asString().isBlank() || nk.asString().isBlank())
                        throw incomplete();
                    cursor = new Cursor("N", fk.asString(), nk.asString());
                    var normalized = new Cursor("N", cursor.fk100().stripTrailing(), cursor.nk100().stripTrailing());
                    if (!visited.add(normalized)) throw incomplete();
                }
                default -> throw incomplete();
            }
        }
        throw incomplete();
    }

    private Map<Id, Snapshot> parseCompleteDay(List<JsonNode> daily) {
        var cancellations = ledger == null ? VerifiedCancellations.NONE : ledger.cancellations(daily);
        var rows = new LinkedHashMap<Id, Snapshot>();
        for (var row : KisExecutions.daily(scope, daily, cancellations)) {
            Id id = row.order().id();
            if (orders.containsKey(id) && !orders.get(id).equals(row.order())) throw incomplete();
            rows.put(id, row);
        }
        return rows;
    }

    private static IllegalStateException incomplete() {
        return new IllegalStateException("Incomplete or conflicting daily lookup");
    }

    static Alert alertFor(Snapshot row, long previousFilled) {
        Id id = row.order().id();
        if (row.filled() > previousFilled)
            return new Alert(new EventKey(id, Kind.FILL, row.filled()), row.order().symbol(),
                    row.state(), row.remaining());
        if (row.state() == State.REJECTED)
            return new Alert(new EventKey(id, Kind.REJECTION, row.rejected()), row.order().symbol(),
                    row.state(), row.remaining());
        return null;
    }

    // Synchronous acknowledgement only. A crash after delivery but before save can replay the same key.
    private void publishPending() {
        if (ledger != null) {
            ledger.publishPending(events);
            return;
        }
        var failed = new HashSet<Id>();
        var iterator = pending.iterator();
        while (iterator.hasNext()) {
            Alert alert = iterator.next();
            if (failed.contains(alert.key().order())) continue;
            try {
                events.publishEvent(alert);
            } catch (RuntimeException failure) {
                failed.add(alert.key().order());
                continue;
            }
            iterator.remove();
            save();
        }
        if (!failed.isEmpty()) throw new IllegalStateException("Execution delivery pending");
    }
}
