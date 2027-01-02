package com.stock.api.auth;

import com.stock.api.kis.*;
import com.stock.api.order.execution.KisExecutions.Id;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.guard.JdbcLiveActions;
import com.stock.api.order.guard.LiveOrderGuard.Mode;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.State;
import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Read-only broker recovery. No browser lease, order channel or order submission is required. */
@Component
@LiveMonitoring
final class LiveExecutionRecovery implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(LiveExecutionRecovery.class);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private record Pending(UUID id, boolean manual) {}
    record Target(long user, long account, LocalDate day) {}
    private final Set<Target> running = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = Executors.newFixedThreadPool(8,
            Thread.ofVirtual().name("live-reconcile-", 0).factory());
    private final boolean production;
    private final int lookbackDays;
    private volatile boolean closing;
    private final LiveOrderController.Server server;
    private final JdbcTemplate db;
    private final JdbcLiveActions journal;
    private final KisAccountResolver accounts;
    private final KisVault vault;
    private final KisAuthenticatedClient reads;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;
    private final Optional<ExecutionFeedStatus> feed;

    LiveExecutionRecovery(LiveOrderController.Server server, DataSource database, KisAccountResolver accounts,
                          KisVault vault, KisAuthenticatedClient reads, ObjectMapper json,
                          ApplicationEventPublisher events, Optional<ExecutionFeedStatus> feed, Environment environment) {
        production = environment.matchesProfiles(KisProfiles.PRODUCTION);
        lookbackDays = production ? environment.getProperty("orders.live.recovery-lookback-days", Integer.class, 7) : 0;
        if (lookbackDays < 0 || lookbackDays > 89) throw new IllegalArgumentException("Invalid recovery lookback");
        this.server = server;
        this.db = new JdbcTemplate(database);
        this.journal = new JdbcLiveActions(database);
        this.accounts = accounts;
        this.vault = vault;
        this.reads = reads;
        this.json = json;
        this.events = events;
        this.feed = feed;
    }

    @EventListener(ContextClosedEvent.class)
    void drain() { closing = true; }

    // Startup and periodic audits also cover a midnight deployment and a feed that has already reconnected.
    void audit() { scan(true); }

    @Scheduled(fixedDelay = 4000, initialDelayString = "${orders.live.recovery-initial-delay:4000}")
    void scan() { scan(false); }

    private void scan(boolean audit) {
        if (closing || server.rules().mode() != Mode.LIVE) return;
        var day = LocalDate.now(server.clock().withZone(SEOUL));
        var since = audit ? day.minusDays(lookbackDays) : day;
        var targets = db.query("""
                SELECT DISTINCT o.user_id, o.account_id, o.trading_day FROM (
                  SELECT user_id, account_id, trading_day FROM live_orders o
                  WHERE trading_day BETWEEN ? AND ? AND (state IN ('OPEN','PARTIALLY_FILLED')
                    OR state='SUBMITTING'
                    OR (state='UNKNOWN' AND broker_order_no IS NOT NULL
                       AND NOT EXISTS (SELECT 1 FROM live_order_events e WHERE e.order_id=o.id
                                       AND e.event_type='MANUAL_REVIEW')))
                  UNION ALL
                  SELECT user_id, account_id, trading_day FROM live_receipt_cancels
                  WHERE trading_day BETWEEN ? AND ? AND state IN ('OPEN','SUBMITTING')
                ) o
                JOIN broker_accounts a ON a.id=o.account_id AND a.user_id=o.user_id
                JOIN broker_account_credentials c ON c.broker_account_id=a.id
                JOIN users u ON u.id=a.user_id
                WHERE a.broker='KIS' AND NOT a.is_mock AND a.disconnected_at IS NULL
                  AND (NOT ? OR u.status='ACTIVE')
                ORDER BY o.trading_day DESC,o.user_id,o.account_id
                """, (rs,i) -> new Target(rs.getLong(1),rs.getLong(2),rs.getObject(3,LocalDate.class)),
                since, day, since, day, production);
        for (var target : targets) {
            if (closing || !running.add(target)) continue;
            try {
                workers.execute(() -> {
                    try { if (!closing) reconcile(target, audit ? RecoveryLease.Trigger.AUDIT : RecoveryLease.Trigger.SCAN); }
                    finally { running.remove(target); }
                });
            } catch (RejectedExecutionException busy) {
                running.remove(target);
                log.warn("KIS reconciliation stage=DEFERRED");
            }
        }
    }

    boolean reconcile(Target target) { return reconcile(target, RecoveryLease.Trigger.DIRECT); }

    private boolean reconcile(Target target, RecoveryLease.Trigger trigger) {
        boolean audit = trigger == RecoveryLease.Trigger.AUDIT;
        long user = target.user(), account = target.account();
        var day = target.day();
        try {
            var today = LocalDate.now(server.clock().withZone(SEOUL));
            if (closing || server.rules().mode() != Mode.LIVE || day.isAfter(today)
                    || day.isBefore(today.minusDays(audit ? lookbackDays : 0)) || !accounts.active(user, account))
                return false;
            if (production && !Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM users WHERE id=? AND status='ACTIVE')", Boolean.class, user)))
                return false;
            var scope = new Scope(new BrokerAccount(account), day);
            try (var lease = RecoveryLease.acquire(db.getDataSource(), scope, trigger)) {
                if (closing) return false;
                reconcileCancellations(target, scope, lease);
                lease.check(scope);
                return reconcileOrders(target, audit, scope, lease);
            }
        } catch (RecoveryLease.Busy busy) {
            return false;
        } catch (RuntimeException | IOException unavailable) {
            log.warn("KIS reconciliation stage=FAILED type={}", unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private boolean reconcileOrders(Target target, boolean audit, Scope scope, RecoveryLease lease) throws IOException {
        long user = target.user(), account = target.account();
        var day = target.day();
        var pending = db.query("""
                SELECT o.id, EXISTS (SELECT 1 FROM live_order_events e WHERE e.order_id=o.id
                                     AND e.event_type='MANUAL_REVIEW') AS manual
                FROM live_orders o WHERE user_id=? AND account_id=? AND trading_day=?
                  AND state IN ('OPEN','PARTIALLY_FILLED','UNKNOWN','SUBMITTING') ORDER BY created_at
                """, (rs,i) -> new Pending(rs.getObject(1, UUID.class), rs.getBoolean(2)), user, account, day);
        if (pending.isEmpty()) return false;
        boolean connected = feed.map(f -> f.connected(user, account)).orElse(false);
        var expected = new HashSet<Id>();
        boolean unresolved = false;
        try (var session = new KisExecutionSession(user, scope, accounts, vault, reads, json, events, db.getDataSource())) {
            for (var order : pending) {
                var entry = journal.find(user, order.id()).orElseThrow();
                var ref = entry.reference();
                if (entry.state() == State.UNKNOWN || entry.state() == State.SUBMITTING) {
                    // Never infer a receipt from matching price/quantity or compete with a pending dispatch.
                    if (order.manual() || (entry.state() == State.SUBMITTING
                            && server.clock().instant().isBefore(entry.createdAt().plusSeconds(360)))) {
                        unresolved = true;
                        continue;
                    }
                    if (ref == null) {
                        // A process may have died after the POST. Keep the reservation, never retry the send.
                        if (entry.state() == State.SUBMITTING) journal.unknown(entry);
                        unresolved = true;
                        continue;
                    }
                    if (!session.recover(lease, entry, () -> {
                        if (!accounts.active(user, account)) throw new SecurityException();
                    }).confirmed()) unresolved = true;
                } else if (entry.state() == State.OPEN || entry.state() == State.PARTIALLY_FILLED) {
                    if (ref == null) unresolved = true;
                    else expected.add(new Id(scope, ref.branch(), ref.orderNumber()));
                }
            }
            if (unresolved) log.warn("KIS reconciliation stage=UNRESOLVED");
            if ((connected && !audit) || expected.isEmpty()) return false;
            var report = session.refresh(lease);
            if (!report.complete() || !report.results().keySet().containsAll(expected)) {
                log.warn("KIS reconciliation stage=INCOMPLETE");
                return false;
            }
            if (!unresolved) log.info("KIS reconciliation stage=VERIFIED");
            return !unresolved;
        }
    }

    private void reconcileCancellations(Target target, Scope scope, RecoveryLease lease) {
        try {
            db.update("""
                    UPDATE live_receipt_cancels SET state='UNKNOWN'
                    WHERE user_id=? AND account_id=? AND trading_day=? AND state='SUBMITTING'
                      AND created_at <= ?
                    """, target.user(), target.account(), target.day(),
                    java.sql.Timestamp.from(server.clock().instant().minusSeconds(360)));
            if (Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM live_receipt_cancels
                    WHERE user_id=? AND account_id=? AND trading_day=? AND state='OPEN')
                    """, Boolean.class, target.user(), target.account(), target.day()))) {
                lease.check(scope);
                var history = reads.executeRead(target.user(), target.account(), new KisReadRequest.DailyOrders(target.day()));
                if (target.day().equals(history.date()) && accounts.active(target.user(), target.account()))
                    lease.apply(scope, () -> KisReceiptCancels.reconcile(db, target.user(), target.account(), history));
            }
        } catch (RuntimeException unavailable) {
            // A failed cancellation lookup must not suppress fill recovery for this account.
            log.warn("KIS cancellation reconciliation stage=FAILED type={}", unavailable.getClass().getSimpleName());
        }
    }

    @Override public void close() {
        drain();
        workers.shutdown();
        try {
            if (!workers.awaitTermination(10, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException interrupted) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
