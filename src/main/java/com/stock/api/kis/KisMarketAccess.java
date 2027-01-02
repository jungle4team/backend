package com.stock.api.kis;

import com.stock.api.market.stream.LiveMarketHealth;
import com.stock.api.market.stream.MarketFeedHealth;
import com.stock.api.auth.AccountMarketHandshake.Member;
import com.stock.api.auth.AccountSession;
import com.stock.api.market.candle.JdbcCandleStore;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.stream.MarketEvent;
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

/** One quote provider per process and KST trading day. Viewer identity never selects a broker key. */
@Component
@ConditionalOnProperty(name = "market.provider", havingValue = "kis", matchIfMissing = true)
@Profile(KisProfiles.ACCOUNT)
@ConditionalOnProperty(name = "market.websocket.enabled", havingValue = "true")
final class KisMarketAccess implements MarketAccess, LiveMarketHealth, MarketFeedHealth, AutoCloseable {
    private final KisServerQuotes quotes;
    private final KisMarketClient client;
    private final JdbcCandleStore candles;
    private final ApplicationEventPublisher events;
    private final Optional<KisPrivateExecutions> executions;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<Scope, Viewer> viewers = new IdentityHashMap<>();
    private Feed feed;
    private boolean closed;
    // SubscriptionKey uses a numeric namespace. Never reuse a retired feed's ID for a new session.
    private long nextFeedId = Long.MAX_VALUE;

    KisMarketAccess(KisServerQuotes quotes, KisMarketClient client, JdbcCandleStore candles,
                    ApplicationEventPublisher events, Optional<KisPrivateExecutions> executions) {
        this.quotes = quotes;
        this.client = client;
        this.candles = candles;
        this.events = events;
        this.executions = executions;
    }

    /** Account ownership is checked by the order service. Another viewer's selection is not sufficient.
     * Keep the selected lease and the health check under the same provider lock. */
    private KisChartSubscription selectedChart(long userId, MarketKey key, AccountSession login) {
        for (var viewer : viewers.values()) {
            var chart = viewer.chart;
            if (viewer.feed == feed && viewer.member.userId() == userId && viewer.valid()
                    && (login == null || viewer.member.belongsTo(login))
                    && chart != null && chart.holdsSelectedBook(key)) return chart;
        }
        return null;
    }

    @Override public synchronized Snapshot snapshot() {
        if (closed || !quotes.enabled()) return new Snapshot(State.DISABLED);
        if (feed == null) return new Snapshot(State.IDLE);
        return feed.active() ? feed.provider.marketSnapshot() : new Snapshot(State.STALE);
    }

    @Override public synchronized boolean eligible(long userId, MarketKey key) {
        if (closed || feed == null || !feed.active()) return false;
        synchronized (feed.provider) {
            var chart = selectedChart(userId, key, null);
            return chart != null && chart.displays(key) && feed.provider.eligible(key)
                    && chart.freshTick(key, feed.provider.clock().instant(), 3000).isPresent();
        }
    }

    @Override public synchronized ManualStatus manualLimit(long userId, MarketKey key) {
        if (closed || feed == null || !feed.active()) return ManualStatus.DISCONNECTED;
        synchronized (feed.provider) {
            var chart = selectedChart(userId, key, null);
            if (chart == null) return ManualStatus.WRONG_VIEW;
            var status = feed.provider.manualLimit(key);
            if (status != ManualStatus.READY) return status;
            // The slot can be healthy while the tab's cached event is stale or from a prior generation.
            return chart.displays(key) ? ManualStatus.READY : ManualStatus.BOOK_STALE;
        }
    }

    @Override public synchronized Optional<MarketEvent.Book> selectedBook(AccountSession login, MarketKey key) {
        if (closed || feed == null || !feed.active()) return Optional.empty();
        synchronized (feed.provider) {
            var chart = selectedChart(login.userId(), key, login);
            if (chart == null || feed.provider.manualLimit(key) != ManualStatus.READY) return Optional.empty();
            return chart.view().book();
        }
    }

    @Override public Optional<Scope> authorize(Principal principal) {
        if (!(principal instanceof Member member) || !member.valid() || !quotes.enabled()) return Optional.empty();
        // Keep optional private ownership checks and database I/O outside the common quote lock.
        var viewer = new Viewer(member);
        boolean attached = false;
        try {
            synchronized (this) {
                if (closed || !member.valid()) return Optional.empty();
                if (feed != null && !feed.active()) retire();
                if (feed == null) feed = new Feed(nextFeedId--);
                viewer.feed = feed;
                var scope = feed.charts.scope(feed.id, viewer::valid, chart -> viewer.chart = chart).orElseThrow();
                viewers.put(scope, viewer);
                attached = true;
                return Optional.of(scope);
            }
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        } finally {
            if (!attached) {
                synchronized (this) {
                    if (feed != null && feed == viewer.feed && viewers.isEmpty()) retire();
                }
                viewer.release();
            }
        }
    }

    @Override public void release(Scope scope) {
        Viewer viewer;
        synchronized (this) {
            viewer = viewers.remove(scope);
            if (viewer == null) return;
            viewer.released = true;
            if (feed == viewer.feed && viewers.values().stream().noneMatch(v -> v.feed == feed)) retire();
        }
        viewer.release();
    }

    @Scheduled(fixedDelay = 5000)
    synchronized void revalidate() {
        if (feed != null && !feed.active()) retire();
    }

    private void retire() {
        feed.revoked = true;
        feed.provider.close();
        feed = null;
    }

    @Override public void close() {
        List<Viewer> remaining;
        synchronized (this) {
            closed = true;
            if (feed != null) retire();
            remaining = List.copyOf(viewers.values());
            viewers.clear();
        }
        remaining.forEach(Viewer::release);
        workers.shutdownNow();
    }

    private final class Viewer {
        final Member member;
        final Runnable detach;
        volatile boolean released;
        volatile KisChartSubscription chart;
        Feed feed;

        Viewer(Member member) {
            this.member = member;
            detach = executions.map(service -> service.join(member)).orElse(() -> {});
        }

        boolean valid() { return !released && member.valid(); }

        void release() {
            released = true;
            detach.run();
        }
    }

    private final class Feed {
        final long id;
        final KisMarketProvider provider;
        final KisChartFeed charts;
        final LocalDate day;
        volatile boolean revoked;

        Feed(long id) {
            this.id = id;
            var keys = quotes.keys();
            Supplier<String> token = () -> {
                requireActive();
                var value = quotes.token().value();
                requireActive();
                return value;
            };
            provider = new KisMarketProvider(client, id, keys.appKey(), keys.appSecret(),
                    new MarketRecovery.Policy(5000, 10000, 90000, 12000),
                    () -> CompletableFuture.supplyAsync(token, workers), events);
            day = LocalDate.now(provider.clock());
            try {
                var repair = client.minuteRepair(provider.clock(), keys.appKey(), keys.appSecret(),
                        token, this::requireActive);
                charts = provider.bindCharts(id, this::active, candles, repair);
            } catch (RuntimeException failure) {
                revoked = true;
                provider.close();
                throw failure;
            }
        }

        boolean active() { return !revoked && day.equals(LocalDate.now(provider.clock())); }

        private void requireActive() {
            if (!active()) throw new CancellationException();
        }
    }
}
