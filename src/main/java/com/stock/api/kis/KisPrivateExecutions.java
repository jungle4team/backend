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
final class KisPrivateExecutions implements ExecutionFeedStatus, ExecutionSubscriptions, AutoCloseable {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(KisPrivateExecutions.class);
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

    @Override public boolean connected(long userId, long accountId) {
        return snapshot(userId, accountId).connected();
    }

    @Override public Snapshot snapshot(long userId, long accountId) {
        KisMarketProvider socket;
        synchronized (this) {
            var watch = watches.get(userId);
            if (closed || watch == null) return Snapshot.IDLE;
            socket = watch.connection;
        }
        // Do not hold the shared watch lock while inspecting a single provider.
        return socket != null && socket.accountId() == accountId ? socket.executionSnapshot() : Snapshot.IDLE;
    }

    @Override public Runnable subscribe(Member member) { return join(member); }

    Runnable join(Member member) {
        Watch watch;
        synchronized (this) {
            if (closed || !member.valid()) return () -> {};
            watch = watches.computeIfAbsent(member.userId(), Watch::new);
            watch.viewers.add(member);
        }
        if (watch.connection == null) watch.refresh();
        return () -> leave(watch, member);
    }

    private void leave(Watch watch, Member member) {
        synchronized (this) {
            watch.viewers.remove(member);
            if (!watch.viewers.isEmpty() || !watches.remove(watch.user, watch)) return;
        }
        watch.disconnect();
    }

    @TransactionalEventListener
    public void changed(ConnectionsChanged change) {
        Watch watch;
        synchronized (this) {
            watch = watches.get(change.userId());
        }
        if (watch != null) watch.disconnect();
    }

    @Scheduled(fixedDelay = 5000)
    void revalidate() {
        List<Watch> snapshot;
        synchronized (this) {
            snapshot = List.copyOf(watches.values());
        }
        snapshot.forEach(Watch::refresh);
    }

    @Override public void close() {
        List<Watch> snapshot;
        synchronized (this) {
            closed = true;
            snapshot = List.copyOf(watches.values());
            snapshot.forEach(watch -> watch.viewers.clear());
            watches.clear();
        }
        snapshot.forEach(Watch::disconnect);
    }

    private final class Watch {
        final long user;
        final Set<Member> viewers = new CopyOnWriteArraySet<>();
        volatile KisMarketProvider connection;
        private KisAccountResolver.Authorized owner;
        private LocalDate day;
        private Object inFlight;
        private KisMarketProvider pending;

        Watch(long user) { this.user = user; }

        synchronized void disconnect() {
            inFlight = null;
            closeConnection();
            if (pending != null) {
                pending.close();
                pending = null;
            }
        }

        private void closeConnection() {
            var previous = connection;
            connection = null;
            owner = null;
            if (previous != null) previous.close();
        }

        boolean valid() { return viewers.stream().anyMatch(Member::valid); }
        boolean permitted(long account) {
            return viewers.stream().anyMatch(m -> m.valid() && m.permits(account));
        }

        private boolean stillValid(Object attempt) {
            if (inFlight != attempt) return false;
            if (valid()) return true;
            disconnect();
            return false;
        }

        void refresh() {
            // Invalidation cancels only this attempt. A later join may start a new one immediately.
            var attempt = new Object();
            synchronized (this) {
                if (!valid()) {
                    disconnect();
                    return;
                }
                if (inFlight != null) return;
                inFlight = attempt;
            }
            try {
                long account = accounts.requireSingleActive(user);
                var current = accounts.requireOwnedAccount(user, account);
                KisMarketProvider socket;
                String htsId;
                synchronized (this) {
                    if (!stillValid(attempt)) return;
                    if (!permitted(account)) { disconnect(); return; }
                    if (connection != null && connection.accountId() == account
                            && day.equals(LocalDate.now(connection.clock())) && owner.owner().equals(current.owner())
                            && owner.sealed().version() == current.sealed().version()
                            && Arrays.equals(owner.sealed().nonce(), current.sealed().nonce())
                            && Arrays.equals(owner.sealed().ciphertext(), current.sealed().ciphertext())
                            && Arrays.equals(owner.sealed().fingerprint(), current.sealed().fingerprint())) return;
                    closeConnection();
                    var input = vault.open(current.owner(), current.sealed());
                    if (!KisCredentials.REAL.equals(input.environment()) || serverKey.equals(input.appKey())) {
                        log.warn("KIS private WS stage=ACCOUNT_POLICY");
                        return;
                    }
                    htsId = input.htsId();
                    socket = new KisMarketProvider(client, account, input.appKey(), input.appSecret(),
                            new Policy(5000, 10000, 90000, 12000),
                            () -> CompletableFuture.failedFuture(new IllegalStateException("Private notices only")),
                            events, 1);
                    pending = socket;
                }
                // Attachment also checks ownership in the database. Keep this socket inactive until it returns.
                executions.attach(user, account, socket, htsId, () -> connection == socket && permitted(account));
                synchronized (this) {
                    if (!stillValid(attempt)) return;
                    owner = current;
                    day = LocalDate.now(socket.clock());
                    pending = null;
                    connection = socket;
                }
            } catch (RuntimeException unavailable) {
                if (!(unavailable instanceof org.springframework.web.server.ResponseStatusException))
                    log.warn("KIS private WS stage=ATTACH_FAILED type={}", unavailable.getClass().getSimpleName());
                // A failed lookup from an invalidated attempt cannot revoke a replacement socket.
                synchronized (this) {
                    if (inFlight == attempt) disconnect();
                }
            } finally {
                synchronized (this) {
                    if (inFlight == attempt) inFlight = null;
                }
            }
        }
    }
}
