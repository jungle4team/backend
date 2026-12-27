package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Objects;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.springframework.context.ApplicationEventPublisher;

/** Adapter for the existing single-symbol KRX client. Both channels share the same upstream session. */
public final class KisMarketProvider implements MarketDataProvider {
    private final long accountId;
    private final Clock clock = Clock.system(KST);
    private final SessionOpener opener;
    private MarketKey active;
    private KisMarketSession session;
    private final Map<SubscriptionKey, Integer> users = new HashMap<>();
    private final ApplicationEventPublisher publisher;
    private boolean closed;

    @FunctionalInterface
    interface SessionOpener { KisMarketSession open(String symbol, ApplicationEventPublisher sink); }

    public KisMarketProvider(KisMarketClient client, long accountId, String appKey, String secret,
                             MarketRecovery.Policy policy, Supplier<CompletableFuture<String>> token,
                             ApplicationEventPublisher publisher) {
        this(accountId, (symbol, sink) -> client.openPublishing(accountId, symbol, appKey, secret,
                policy, token, sink), publisher);
    }

    KisMarketProvider(long accountId, SessionOpener opener, ApplicationEventPublisher publisher) {
        if (accountId <= 0) throw new IllegalArgumentException("Invalid scope");
        this.accountId = accountId;
        this.opener = Objects.requireNonNull(opener);
        this.publisher = Objects.requireNonNull(publisher);
    }

    private void forward(Object event) {
        if (!(event instanceof MarketEvent quote)) return;
        synchronized (this) {
            if (closed || !users.containsKey(quote.key())) return;
        }
        publisher.publishEvent(quote);
    }

    @Override public Source source() { return Source.LIVE; }
    @Override public Clock clock() { return clock; }

    @Override public synchronized Lease acquire(SubscriptionKey key) {
        if (closed) throw new IllegalStateException("Closed provider");
        if (key.source() != source() || accountId != key.accountId() || key.market().venue() != MarketKey.Venue.KRX
                || !LocalDate.now(clock).equals(key.market().tradingDay()))
            throw new IllegalArgumentException("Unsupported live subscription");
        if (session == null) {
            session = Objects.requireNonNull(opener.open(key.market().symbol(), this::forward));
            active = key.market();
        } else if (!active.equals(key.market())) {
            throw new IllegalStateException("Current KIS session supports one symbol");
        }
        users.merge(key, 1, Integer::sum);
        var owned = session;
        return new Lease() {
            private boolean released;
            public SubscriptionKey key() { return key; }
            public boolean isCurrent(long generation) {
                synchronized (KisMarketProvider.this) {
                    return !released && session == owned && LocalDate.now(clock).equals(active.tradingDay())
                            && owned.isCurrent(generation);
                }
            }
            public boolean canEvaluate(long generation) {
                return isCurrent(generation) && owned.canEvaluate(generation);
            }
            public void close() {
                KisMarketSession last = null;
                synchronized (KisMarketProvider.this) {
                    if (released) return;
                    released = true;
                    if (session != owned) return;
                    users.computeIfPresent(key, (k, count) -> count == 1 ? null : count - 1);
                    if (users.isEmpty()) {
                        last = session;
                        session = null;
                    }
                }
                if (last != null) last.close();
            }
        };
    }

    @Override public void close() {
        KisMarketSession last;
        synchronized (this) {
            closed = true;
            users.clear();
            last = session;
            session = null;
        }
        if (last != null) last.close();
    }
}
