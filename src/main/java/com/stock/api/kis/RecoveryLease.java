package com.stock.api.kis;

import com.stock.api.order.execution.KisExecutions.Scope;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Cluster-wide account/day claim. Short statements only: never pin a connection
 * or hold a row lock while waiting for KIS. PostgreSQL supplies all timestamps.
 */
public final class RecoveryLease implements AutoCloseable {
    public enum Trigger { SCAN, AUDIT, DIRECT }
    public static final class Busy extends IllegalStateException {}

    private final JdbcTemplate db;
    private final Scope scope;
    private final UUID owner = UUID.randomUUID();

    private RecoveryLease(DataSource source, Scope scope) {
        db = new JdbcTemplate(source);
        this.scope = scope;
    }

    public static RecoveryLease acquire(DataSource source, Scope scope, Trigger trigger) {
        var lease = new RecoveryLease(source, scope);
        boolean scan = trigger == Trigger.SCAN, audit = trigger == Trigger.AUDIT;
        int claimed = lease.db.update("""
                INSERT INTO live_reconciliation_leases AS l
                    (account_id, trading_day, owner, expires_at, last_scan, last_audit)
                VALUES (?, ?, ?, statement_timestamp() + interval '60 seconds',
                        CASE WHEN ? THEN statement_timestamp() END, CASE WHEN ? THEN statement_timestamp() END)
                ON CONFLICT (account_id, trading_day) DO UPDATE
                SET owner = excluded.owner, expires_at = excluded.expires_at,
                    last_scan = coalesce(excluded.last_scan, l.last_scan),
                    last_audit = coalesce(excluded.last_audit, l.last_audit)
                WHERE (l.owner IS NULL OR l.expires_at <= statement_timestamp())
                  AND (NOT ? OR l.last_scan IS NULL OR l.last_scan <= statement_timestamp() - interval '4 seconds')
                  AND (NOT ? OR l.last_audit IS NULL OR l.last_audit <= statement_timestamp() - interval '60 seconds')
                """, scope.account().id(), scope.day(), lease.owner, scan || audit, audit, scan, audit);
        if (claimed != 1) throw new Busy();
        return lease;
    }

    // Renew between pages and reject a late response if the process stalled or lost ownership.
    public void check(Scope expected) {
        if (!scope.equals(expected) || db.update("""
                UPDATE live_reconciliation_leases SET expires_at = statement_timestamp() + interval '60 seconds'
                WHERE account_id = ? AND trading_day = ? AND owner = ? AND expires_at > statement_timestamp()
                """, scope.account().id(), scope.day(), owner) != 1)
            throw new IllegalStateException("Reconciliation lease lost");
    }

    public void apply(Scope expected, Runnable write) {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        tx.executeWithoutResult(status -> {
            check(expected);
            write.run();
        });
    }

    @Override public void close() {
        db.update("""
                UPDATE live_reconciliation_leases SET owner = NULL, expires_at = NULL
                WHERE account_id = ? AND trading_day = ? AND owner = ?
                """, scope.account().id(), scope.day(), owner);
    }
}
