package com.stock.api.kis;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.market.model.MarketKey;
import com.stock.api.order.guard.JdbcLiveOrderJournal;
import com.stock.api.order.guard.LiveOrderPreview;
import com.stock.api.order.guard.LiveOrderGuard;
import com.stock.api.order.guard.LiveOrderGuard.*;
import com.stock.api.order.guard.LiveOrderSender;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.LimitOrder;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.LongFunction;

/** Explicit server composition only. No HTTP, voice, demo or scheduled submit route. */
public final class KisLiveOrders {
    public record CancelWindow(MarketKey key, Instant sampledAt, Instant sessionEnd) {}

    /** Server-owned state. Read the current principal and locks anew on each check. */
    public interface Policy {
        default boolean requireExactSell() { return false; }
        default boolean manualLimits() { return false; }
        default Supplier<Market> prepareNewLimit(long user, BrokerAccount account, MarketKey key, long price) {
            return prepareMarket(user, account, key, price);
        }
        default Mode mode() { return Mode.DISABLED; }
        long currentUserId();
        boolean tradingLocked(long userId, BrokerAccount account);
        InstrumentLimits draftLimits(long userId, BrokerAccount account, MarketKey key, long price);
        Market market(long userId, BrokerAccount account, MarketKey key, long price);
        /** A cancel does not set a price. Recheck only local facts after reserving the order permit. */
        default Supplier<CancelWindow> prepareCancellation(long user, BrokerAccount account, MarketKey key) {
            throw new IllegalStateException("Missing cancel session check");
        }
        /** Market-price orders (including revisions) require an independent VI check. */
        default Supplier<Market> prepareMarketPrice(long user, BrokerAccount account, MarketKey key) {
            throw new IllegalStateException("Missing volatility interruption check");
        }
        /** Complete broker reads before taking a send permit. Only local checks may run under the permit. */
        default Supplier<Market> prepareMarket(long user, BrokerAccount account, MarketKey key, long price) {
            return () -> market(user, account, key, price);
        }
    }

    private final Policy policy;
    private final KisAccountResolver accounts;
    private final JdbcLiveOrderJournal journal;
    private final InstantSource clock;
    private final Duration maxAge;
    private final KisOrderCapacity capacity;
    private final KisAuthenticatedClient reads;
    private final LongFunction<LiveOrderSender> channels;

    public KisLiveOrders(Policy policy, KisAccountResolver accounts, JdbcLiveOrderJournal journal,
                         InstantSource clock, Duration maxAge, KisAuthenticatedClient reads,
                         LongFunction<LiveOrderSender> channels) {
        this.policy = policy;
        this.accounts = accounts;
        this.journal = journal;
        this.clock = clock;
        this.maxAge = maxAge;
        this.reads = reads;
        this.capacity = new KisOrderCapacity(reads, clock);
        this.channels = channels;
    }

    private long principal() {
        if (policy.mode() != Mode.LIVE) throw new IllegalStateException("Live orders disabled");
        long user = policy.currentUserId();
        if (user <= 0) throw new SecurityException("Authentication required");
        return user;
    }

    public Draft draft(LimitOrder order) {
        return draft(order, false);
    }

    public Draft draftForReview(LimitOrder order) {
        return draft(order, true);
    }

    private Draft draft(LimitOrder order, boolean includePreview) {
        long user = principal();
        if (!(order.key().account() instanceof BrokerAccount account))
            throw new SecurityException("Broker account required");
        accounts.requireOwnedAccount(user, account.id());
        if (policy.tradingLocked(user, account)) throw new SecurityException("Trading locked");
        var key = new MarketKey(order.symbol(), order.venue(), order.tradingDay());
        policy.draftLimits(user, account, key, order.limitPrice()).requireLimit(order);
        var preview = LiveOrderPreview.NONE;
        if (includePreview) {
            Math.multiplyExact(order.limitPrice(), order.quantity());
            var balance = reads.executeRead(user, account.id(), new KisReadRequest.Balance());
            if (principal() != user || policy.tradingLocked(user, account)) throw new SecurityException();
            accounts.requireOwnedAccount(user, account.id());
            // A limit may have changed while the balance request was in flight.
            policy.draftLimits(user, account, key, order.limitPrice()).requireLimit(order);
            preview = LiveOrderPreview.estimate(balance, order.symbol(), order.side(), order.quantity(), order.limitPrice());
        }
        return journal.saveDraft(user, account, new Draft(UUID.randomUUID(), user, order, clock.instant()), preview);
    }

    /** Read the trusted draft from storage. The caller supplies only the independently reviewed terms. */
    public LiveOrderSender.Decision submit(UUID draftId, LimitOrder reviewed, boolean confirmed) {
        long user = principal();
        var saved = journal.find(user, draftId).orElseThrow(() -> new SecurityException("Unknown draft"));
        Checks checks = new Checks() {
            public boolean requireExactSell() { return policy.requireExactSell(); }
            public boolean manualLimits() { return policy.manualLimits(); }
            public Mode mode() { return policy.mode(); }
            public long currentUserId() { return policy.currentUserId(); }
            public Access access(long id, BrokerAccount account) {
                accounts.requireOwnedAccount(id, account.id());
                return new Access(id, true, policy.tradingLocked(id, account));
            }
            public Market market(long id, BrokerAccount account, MarketKey key, long price) {
                return policy.prepareNewLimit(id, account, key, price).get();
            }
            public Supplier<Market> prepareMarket(long id, BrokerAccount account, MarketKey key, long price) {
                return policy.prepareNewLimit(id, account, key, price);
            }
            public BuyLimits buyLimits(long id, MarketKey key) { return journal.buyLimits(id, key); }
        };
        return new LiveOrderGuard(clock, maxAge, checks, capacity, journal,
                account -> channels.apply(user).channel(account)).submit(user, saved.draft(), reviewed, confirmed);
    }
}
