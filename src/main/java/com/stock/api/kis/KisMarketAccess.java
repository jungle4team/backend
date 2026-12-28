package com.stock.api.kis;

import com.stock.api.auth.AccountMarketHandshake.Member;
import com.stock.api.auth.BrokerAccountService.ConnectionsChanged;
import com.stock.api.auth.KisAccountResolver;
import com.stock.api.market.candle.JdbcCandleStore;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.web.MarketAccess;
import java.security.Principal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/** One account provider across tabs. Polling a scope must never do JDBC or acquire the provider lock. */
@Component
@Profile("local & !prod & !demo")
@ConditionalOnProperty(name = "market.websocket.enabled", havingValue = "true")
final class KisMarketAccess implements MarketAccess, LiveMarketHealth, AutoCloseable {
    private final KisAccountResolver accounts;
    private final KisVault vault;
    private final KisTokenProvider tokens;
    private final KisMarketClient client;
    private final JdbcCandleStore candles;
    private final ApplicationEventPublisher events;
    private final List<KisMarketAttachment> attachments;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<Long, Feed> feeds = new HashMap<>();
    private final Map<Scope, Runnable> releases = new IdentityHashMap<>();
    private boolean closed;

    KisMarketAccess(KisAccountResolver accounts, KisVault vault, KisTokenProvider tokens, KisMarketClient client,
                    JdbcCandleStore candles, ApplicationEventPublisher events, List<KisMarketAttachment> attachments) {
        this.accounts = accounts;
        this.vault = vault;
        this.tokens = tokens;
        this.client = client;
        this.candles = candles;
        this.events = events;
        this.attachments = attachments;
    }

    private record Account(long userId, long id, KisAccountResolver.Authorized access) {
        boolean matches(Account other) {
            var a = access.sealed();
            var b = other.access.sealed();
            return id == other.id && access.owner().equals(other.access.owner()) && a.version() == b.version()
                    && Arrays.equals(a.nonce(), b.nonce()) && Arrays.equals(a.ciphertext(), b.ciphertext())
                    && Arrays.equals(a.fingerprint(), b.fingerprint());
        }
    }

    private Account resolve(long userId) {
        long id = accounts.requireSingleActive(userId);
        return new Account(userId, id, accounts.requireOwnedAccount(userId, id));
    }

    @Override public synchronized boolean eligible(long userId, long accountId, MarketKey key) {
        var feed = feeds.get(userId);
        return !closed && feed != null && feed.account.id == accountId && feed.day.equals(key.tradingDay())
                && feed.active() && feed.provider.eligible(key);
    }

    @Override public synchronized Optional<Scope> authorize(Principal principal) {
        if (closed || !(principal instanceof Member member) || !member.valid()) return Optional.empty();
        long userId = member.userId();
        try {
            var account = resolve(userId);
            var existing = feeds.get(userId);
            if (existing != null && (!existing.active() || !existing.account.matches(account))) retire(existing);
            if (!member.valid()) return Optional.empty();
            var lease = new Lease(member);
            var feed = feeds.computeIfAbsent(userId, ignored -> new Feed(account, lease));
            feed.sessions.add(lease);
            var scope = feed.charts.scope(account.id, lease::valid);
            if (scope.isEmpty()) drop(feed, lease);
            else releases.put(scope.get(), () -> drop(feed, lease));
            return scope;
        } catch (RuntimeException unavailable) {
            revoke(userId);
            return Optional.empty();
        }
    }

    @Override public synchronized void release(Scope scope) {
        var release = releases.remove(scope);
        if (release != null) release.run();
    }

    private void drop(Feed feed, Lease lease) {
        lease.released = true;
        feed.sessions.remove(lease);
        if (feed.sessions.isEmpty()) retire(feed);
    }

    private synchronized void retire(Feed feed) {
        if (!feeds.remove(feed.account.userId, feed)) return;
        feed.revoked = true;
        feed.provider.close();
    }

    private void revoke(long userId) {
        var feed = feeds.get(userId);
        if (feed != null) retire(feed);
    }

    @TransactionalEventListener
    public synchronized void changed(ConnectionsChanged change) {
        revoke(change.userId());
    }

    // Detect changes committed outside this process. Leave tick callbacks free of DB work.
    @Scheduled(fixedDelay = 5000)
    void revalidate() {
        List<Feed> current;
        synchronized (this) { current = List.copyOf(feeds.values()); }
        for (var feed : current) {
            try {
                if (!feed.active() || !feed.account.matches(resolve(feed.account.userId))) retire(feed);
            } catch (RuntimeException unavailable) {
                retire(feed);
            }
        }
    }

    @Override public synchronized void close() {
        closed = true;
        List.copyOf(feeds.values()).forEach(this::retire);
        releases.clear();
        workers.shutdownNow();
    }

    private static final class Lease {
        private final Member member;
        private volatile boolean released;

        Lease(Member member) {
            this.member = member;
        }

        boolean valid() { return !released && member.valid(); }
    }

    private final class Feed {
        private final Account account;
        private final KisMarketProvider provider;
        private final KisChartFeed charts;
        private final LocalDate day;
        private final Set<Lease> sessions = new CopyOnWriteArraySet<>();
        private volatile boolean revoked;

        Feed(Account account, Lease first) {
            this.account = account;
            sessions.add(first);
            var input = vault.open(account.access.owner(), account.access.sealed());
            if (!KisCredentials.REAL.equals(input.environment())) throw new IllegalStateException();
            Supplier<String> token = () -> {
                requireActive();
                if (!account.matches(resolve(account.userId))) throw new CancellationException();
                var value = tokens.get(account.userId, account.id, input).value();
                requireActive();
                return value;
            };
            provider = new KisMarketProvider(client, account.id, input.appKey(), input.appSecret(),
                    new MarketRecovery.Policy(5000, 10000, 90000, 12000),
                    () -> CompletableFuture.supplyAsync(token, workers), events);
            day = LocalDate.now(provider.clock());
            try {
                var repair = client.minuteRepair(provider.clock(), input.appKey(), input.appSecret(),
                        token, this::requireActive);
                charts = provider.bindCharts(account.id, this::active, candles, repair);
                for (var attachment : attachments)
                    attachment.attach(account.userId, account.id, provider, input.htsId(), this::active);
            } catch (RuntimeException failure) {
                revoked = true;
                provider.close();
                throw failure;
            }
        }

        boolean active() {
            if (revoked || !day.equals(LocalDate.now(provider.clock()))) return false;
            for (var lease : sessions) if (lease.valid()) return true;
            return false;
        }

        private void requireActive() {
            if (!active()) throw new CancellationException();
        }
    }
}
