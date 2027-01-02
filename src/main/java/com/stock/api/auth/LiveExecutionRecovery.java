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
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Read-only broker recovery. No browser lease, order channel or order submission is required. */
@Component
@Profile("local & !prod & !demo & !mock-orders")
@ConditionalOnProperty(name = "orders.live.enabled", havingValue = "true")
final class LiveExecutionRecovery implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(LiveExecutionRecovery.class);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private record Pending(UUID id, boolean manual) {}
    record Target(long user, long account, LocalDate day) {}
    private final Set<Target> running = ConcurrentHashMap.newKeySet();
    private final SimpleAsyncTaskExecutor workers = new SimpleAsyncTaskExecutor("live-reconcile-");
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
                          ApplicationEventPublisher events, Optional<ExecutionFeedStatus> feed) {
        this.server = server;
        this.db = new JdbcTemplate(database);
        this.journal = new JdbcLiveActions(database);
        this.accounts = accounts;
        this.vault = vault;
        this.reads = reads;
        this.json = json;
        this.events = events;
        this.feed = feed;
        workers.setVirtualThreads(true);
        workers.setConcurrencyLimit(8);
        workers.setRejectTasksWhenLimitReached(true);
        workers.setCancelRemainingTasksOnClose(true);
    }

    @Scheduled(fixedDelay = 4000, initialDelayString = "${orders.live.recovery-initial-delay:4000}")
    void scan() {
        if (server.rules().mode() != Mode.LIVE) return;
        var day = LocalDate.now(server.clock().withZone(SEOUL));
        var targets = db.query("""
                SELECT DISTINCT o.user_id, o.account_id FROM live_orders o
                JOIN broker_accounts a ON a.id=o.account_id AND a.user_id=o.user_id
                JOIN broker_account_credentials c ON c.broker_account_id=a.id
                WHERE a.broker='KIS' AND NOT a.is_mock AND a.disconnected_at IS NULL
                  AND o.trading_day=? AND (o.state IN ('OPEN','PARTIALLY_FILLED')
                    OR (o.state IN ('UNKNOWN','SUBMITTING') AND o.broker_order_no IS NOT NULL
                       AND NOT EXISTS (SELECT 1 FROM live_order_events e WHERE e.order_id=o.id
                                       AND e.event_type='MANUAL_REVIEW')))
                ORDER BY o.user_id,o.account_id
                """, (rs,i) -> new Target(rs.getLong(1),rs.getLong(2),day), day);
        for (var target : targets) {
            if (!running.add(target)) continue;
            try {
                workers.execute(() -> {
                    try { reconcile(target); }
                    finally { running.remove(target); }
                });
            } catch (TaskRejectedException busy) {
                running.remove(target);
                log.warn("KIS reconciliation stage=DEFERRED");
            }
        }
    }

    boolean reconcile(Target target) {
        long user = target.user(), account = target.account();
        var day = target.day();
        try {
            if (server.rules().mode() != Mode.LIVE || !day.equals(LocalDate.now(server.clock().withZone(SEOUL)))
                    || !accounts.active(user, account)) return false;
            var scope = new Scope(new BrokerAccount(account), day);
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
                        if (order.manual() || ref == null || (entry.state() == State.SUBMITTING
                                && server.clock().instant().isBefore(entry.createdAt().plusSeconds(360)))) {
                            unresolved = true;
                            continue;
                        }
                        if (!session.recover(entry, () -> {
                            if (!accounts.active(user, account)) throw new SecurityException();
                        }).confirmed()) unresolved = true;
                    } else if (entry.state() == State.OPEN || entry.state() == State.PARTIALLY_FILLED) {
                        if (ref == null) unresolved = true;
                        else expected.add(new Id(scope, ref.branch(), ref.orderNumber()));
                    }
                }
                if (unresolved) log.warn("KIS reconciliation stage=UNRESOLVED");
                if (connected || expected.isEmpty()) return false;
                var report = session.refresh();
                if (!report.complete() || !report.results().keySet().containsAll(expected)) {
                    log.warn("KIS reconciliation stage=INCOMPLETE");
                    return false;
                }
                if (!unresolved) log.info("KIS reconciliation stage=VERIFIED");
                return !unresolved;
            }
        } catch (RuntimeException | IOException unavailable) {
            log.warn("KIS reconciliation stage=FAILED type={}", unavailable.getClass().getSimpleName());
            return false;
        }
    }

    @Override public void close() { workers.close(); }
}
