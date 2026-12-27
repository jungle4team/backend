package com.stock.api.kis;

import com.stock.api.auth.AccountMarketHandshake.Member;
import com.stock.api.auth.BrokerAccountService.ConnectionsChanged;
import com.stock.api.auth.KisAccountResolver;
import com.stock.api.market.recovery.MarketRecovery.Policy;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArraySet;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/** Opt-in, owner-only HTS sockets. They never acquire a chart lease or borrow the quote server's key. */
@Component
@Profile("local & !prod & !demo")
@ConditionalOnProperty(name = "market.executions.enabled", havingValue = "true")
final class KisPrivateExecutions implements AutoCloseable {
    private final KisAccountResolver accounts;
    private final KisVault vault;
    private final KisMarketClient client;
    private final KisMarketAttachment executions;
    private final ApplicationEventPublisher events;
    private final String serverKey;
    private final Map<Long, Watch> watches = new HashMap<>();
    private boolean closed;

    KisPrivateExecutions(KisAccountResolver accounts, KisVault vault, KisMarketClient client,
                         KisMarketAttachment executions, ApplicationEventPublisher events,
                         @Value("${market.server.app-key:}") String serverKey) {
        this.accounts = accounts;
        this.vault = vault;
        this.client = client;
        this.executions = executions;
        this.events = events;
        this.serverKey = serverKey;
    }

    synchronized Runnable join(Member member) {
        if (closed || !member.valid()) return () -> {};
        var watch = watches.computeIfAbsent(member.userId(), Watch::new);
        watch.viewers.add(member);
        if (watch.connection == null) watch.refresh();
        return () -> leave(watch, member);
    }

    private synchronized void leave(Watch watch, Member member) {
        watch.viewers.remove(member);
        if (watch.viewers.isEmpty() && watches.remove(watch.user, watch)) watch.disconnect();
    }

    @TransactionalEventListener
    public synchronized void changed(ConnectionsChanged change) {
        var watch = watches.get(change.userId());
        if (watch != null) watch.disconnect();
    }

    @Scheduled(fixedDelay = 5000)
    synchronized void revalidate() {
        for (var watch : watches.values()) watch.refresh();
    }

    @Override public synchronized void close() {
        closed = true;
        watches.values().forEach(Watch::disconnect);
        watches.clear();
    }

    private final class Watch {
        final long user;
        final Set<Member> viewers = new CopyOnWriteArraySet<>();
        volatile KisMarketProvider connection;
        private KisAccountResolver.Authorized owner;
        private LocalDate day;

        Watch(long user) { this.user = user; }

        void disconnect() {
            var previous = connection;
            connection = null;
            if (previous != null) previous.close();
        }

        boolean valid() { return viewers.stream().anyMatch(Member::valid); }

        void refresh() {
            try {
                if (!valid()) {
                    disconnect();
                    return;
                }
                long account = accounts.requireSingleActive(user);
                var current = accounts.requireOwnedAccount(user, account);
                if (connection != null && connection.accountId() == account
                        && day.equals(LocalDate.now(connection.clock())) && owner.owner().equals(current.owner())
                        && owner.sealed().version() == current.sealed().version()
                        && Arrays.equals(owner.sealed().nonce(), current.sealed().nonce())
                        && Arrays.equals(owner.sealed().ciphertext(), current.sealed().ciphertext())
                        && Arrays.equals(owner.sealed().fingerprint(), current.sealed().fingerprint())) return;
                disconnect();
                var input = vault.open(current.owner(), current.sealed());
                if (!KisCredentials.REAL.equals(input.environment()) || serverKey.equals(input.appKey())) return;
                var socket = new KisMarketProvider(client, account, input.appKey(), input.appSecret(),
                        new Policy(5000, 10000, 90000, 12000),
                        () -> CompletableFuture.failedFuture(new IllegalStateException("Private notices only")),
                        events, 1);
                connection = socket;
                owner = current;
                day = LocalDate.now(socket.clock());
                executions.attach(user, account, socket, input.htsId(), () -> connection == socket && valid());
            } catch (RuntimeException unavailable) {
                // A missing, ambiguous or revoked trading account must not revoke the user's public charts.
                disconnect();
            }
        }
    }
}
