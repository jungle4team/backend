package com.stock.api.kis;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.order.execution.ExecutionRecovery;
import com.stock.api.order.execution.KisExecutions;
import com.stock.api.order.execution.KisExecutions.Scope;
import java.io.IOException;
import com.stock.api.order.guard.JdbcLiveActions.Entry;
import com.stock.api.order.port.OrderGateway.State;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.ObjectMapper;

/** One authenticated worker per real account/day. No automatic socket connection or trading. */
public final class KisExecutionSession implements AutoCloseable {
    private final long userId;
    private final Scope scope;
    private final KisAccountResolver resolver;
    private final KisVault vault;
    private final KisAuthenticatedClient client;
    private final ExecutionRecovery recovery;
    private final DataSource database;

    public KisExecutionSession(long userId, Scope scope, KisAccountResolver resolver, KisVault vault,
                               KisAuthenticatedClient client, ObjectMapper json, ApplicationEventPublisher events,
                               DataSource database) {
        this.userId = userId;
        this.database = database;
        this.scope = Objects.requireNonNull(scope);
        this.resolver = Objects.requireNonNull(resolver);
        this.vault = Objects.requireNonNull(vault);
        this.client = Objects.requireNonNull(client);
        authorize();
        recovery = ExecutionRecovery.jdbc(scope, json, this::fetch, events, database);
    }

    Scope scope() { return scope; }

    private KisAccountResolver.Authorized authorize() {
        return resolver.requireOwnedAccount(userId, scope.account().id());
    }

    private ExecutionRecovery.Page fetch(Scope requested, ExecutionRecovery.Cursor cursor) {
        if (!scope.equals(requested)) throw new SecurityException("Wrong execution scope");
        var page = client.executeRead(userId, scope.account().id(), new KisReadRequest.ExecutionPage(
                scope.day(), cursor.fk100(), cursor.nk100(), "N".equals(cursor.trCont())));
        return new ExecutionRecovery.Page(scope, page.continuation(), page.body().toString());
    }

    public State recover(RecoveryLease lease, Entry entry, Runnable checkSession) {
        return review(lease, entry, checkSession).state();
    }

    public ExecutionRecovery.Review review(RecoveryLease lease, Entry entry, Runnable checkSession) {
        if (userId != entry.userId()) throw new SecurityException("Wrong owner");
        var first = authorize();
        return recovery.review(entry, () -> {
            checkSession.run();
            var current = authorize();
            if (!first.owner().equals(current.owner()) || !java.util.Arrays.equals(
                    first.sealed().fingerprint(), current.sealed().fingerprint()))
                throw new SecurityException("Account changed");
        }, () -> lease.check(scope));
    }

    /** Reconnects and silent gaps must reconcile even if no new notice arrived. */
    public ExecutionRecovery.Report refresh() {
        try (var lease = RecoveryLease.acquire(database, scope, RecoveryLease.Trigger.DIRECT)) {
            return refresh(lease);
        }
    }

    public ExecutionRecovery.Report refresh(RecoveryLease lease) {
        authorize();
        return recovery.refresh(() -> lease.check(scope));
    }

    /** A single already decrypted record. Only a mapped order can enter the execution ledger. */
    public ExecutionRecovery.Report onNotice(String plaintext) {
        var owner = authorize();
        var input = vault.open(owner.owner(), owner.sealed());
        var notice = KisExecutions.notice(scope, input.accountNumber() + input.productCode(), plaintext);
        // Persist even when another process is doing REST reconciliation.
        if (!recovery.recordAuthenticatedNotice(notice))
            return new ExecutionRecovery.Report(java.util.Map.of(), java.util.Set.of(notice.order().id()));
        return refresh();
    }

    @Override public void close() throws IOException { recovery.close(); }
}
