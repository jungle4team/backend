package com.stock.api.order.guard;

import com.stock.api.market.model.NxtAfterMarket;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.order.guard.LiveOrderSender.Channel;
import com.stock.api.order.guard.LiveOrderSender.Decision;
import com.stock.api.order.port.AccountReader.Capacity;
import com.stock.api.order.port.AccountReader;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.guard.OrderBlock.Reason;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneId;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Server-only entry point. No automatic registration or fallback from simulated orders. */
public final class LiveOrderGuard {
    public enum Mode { DISABLED, REPLAY, VIRTUAL, LIVE }

    /** Loaded from trusted storage. Editing the terms requires a new draft. */
    public record Draft(UUID id, long userId, LimitOrder order, Instant createdAt) {
        public Draft {
            Objects.requireNonNull(id);
            Objects.requireNonNull(order);
            Objects.requireNonNull(createdAt);
            if (userId <= 0) throw new IllegalArgumentException("Invalid owner");
        }
    }

    public record Access(long ownerId, boolean active, boolean locked) {}

    /** Effective limits for new purchases, including outstanding reservations. */
    public record BuyLimits(long perOrder, long dailyRemaining, long ordersRemaining, boolean lossLimitReached) {
        boolean allows(long amount) {
            return !lossLimitReached && ordersRemaining > 0 && amount <= perOrder && amount <= dailyRemaining;
        }
    }

    /** Domestic instrument policy shared by draft creation and dispatch. */
    public interface InstrumentLimits {
        boolean allowed();
        long tickSize();
        long maxQuantity();

        default void requireLimit(LimitOrder order) {
            String detail = "Invalid symbol, price or quantity";
            if (!allowed()) throw new OrderBlock(Reason.SYMBOL_NOT_ALLOWED, detail);
            if (order.limitPrice() <= 1 || tickSize() <= 0 || order.limitPrice() % tickSize() != 0)
                throw new OrderBlock(Reason.INVALID_TICK, detail);
            if (order.quantity() > maxQuantity()) throw new OrderBlock(Reason.QUANTITY_LIMIT, detail);
        }
    }

    /** Server calendar and live feed for this account. Price rules are for the requested limit. */
    public record Market(MarketKey key, boolean tradingDay, MarketPhase phase, Instant sessionEnd,
                         boolean liveAndFresh, Instant quotedAt, long lastPrice, boolean allowed,
                         long minPrice, long maxPrice, long tickSize, long maxQuantity) implements InstrumentLimits {}

    public interface Checks {
        default boolean requireExactSell() { return false; }
        default boolean manualLimits() { return false; }
        default Mode mode() { return Mode.DISABLED; }
        /** Resolve the authenticated principal again, failing on expiry or revocation. */
        long currentUserId();
        Access access(long userId, BrokerAccount account);
        Market market(long userId, BrokerAccount account, MarketKey key, long limitPrice);
        /** Complete broker reads before taking a send permit. Only local checks may run under the permit. */
        default Supplier<Market> prepareMarket(long user, BrokerAccount account, MarketKey key, long price) {
            return () -> market(user, account, key, price);
        }
        BuyLimits buyLimits(long userId, MarketKey key);
    }

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Duration LIFETIME = Duration.ofMinutes(5);
    private final InstantSource clock;
    private final Duration maxAge;
    private final Checks checks;
    private final AccountReader accounts;
    private final LiveOrderJournal journal;
    private final LiveOrderSender sender;

    public LiveOrderGuard(InstantSource clock, Duration maxAge, Checks checks, AccountReader accounts,
                          LiveOrderJournal journal, LiveOrderSender sender) {
        this.clock = Objects.requireNonNull(clock);
        if (!maxAge.isPositive()) throw new IllegalArgumentException("Invalid snapshot lifetime");
        this.maxAge = maxAge;
        this.checks = Objects.requireNonNull(checks);
        this.accounts = Objects.requireNonNull(accounts);
        this.journal = Objects.requireNonNull(journal);
        this.sender = Objects.requireNonNull(sender);
    }

    /** Only a reviewed domestic limit order can enter. Market orders, including during VI, have no route. */
    public Decision submit(long userId, Draft draft, LimitOrder reviewed, boolean confirmed) {
        requireLive(userId);
        LimitOrder order = draft.order();
        if (userId != draft.userId() || !(order.key().account() instanceof BrokerAccount account))
            throw new SecurityException("Invalid live order owner or account");
        if (!confirmed || !order.equals(reviewed)) throw new OrderBlock(Reason.REVIEW_MISMATCH, "Review the order");
        checkTime(draft, clock.instant());
        long amount = Math.multiplyExact(order.limitPrice(), order.quantity());
        var key = new MarketKey(order.symbol(), order.venue(), order.tradingDay());
        if (key.venue() == MarketKey.Venue.NXT && !checks.manualLimits())
            throw new OrderBlock(Reason.ROUTE_UNAVAILABLE);
        checkAccess(userId, account);
        // Keep the single-share REST optimization separate from capacity policy.
        // Larger orders still refresh the exchange phase after the capacity reads.
        boolean manual = checks.manualLimits();
        Supplier<Market> manualMarket = manual && order.quantity() == 1
                ? checks.prepareMarket(userId, account, key, order.limitPrice()) : null;
        Market initial = manualMarket == null ? checks.market(userId, account, key, order.limitPrice()) : manualMarket.get();
        checkMarket(initial, key, order, clock.instant());
        boolean manualBuy = manual && order.side() == Side.BUY;
        if (order.side() == Side.BUY && !checks.buyLimits(userId, key).allows(amount))
            throw new OrderBlock(Reason.BUY_LIMIT, "Buy limit exceeded");

        requireLive(userId);
        Instant now = clock.instant();
        checkTime(draft, now);
        if (!journal.claim(draft, now)) throw new OrderBlock(Reason.ORDER_STATE_CHANGED, "Order unavailable");
        boolean dispatching = false;
        boolean recording = false;
        try {
            requireLive(userId);
            Decision decision;
            try (Channel channel = sender.channel(account)) {
                if (!account.equals(channel.account())) throw new SecurityException("Wrong broker channel");
                // A callback on the submitting thread would otherwise reenter the account monitor.
                if (Thread.holdsLock(channel.monitor())) throw new IllegalStateException("Reentrant live order");
                // Wait behind earlier submissions BEFORE sampling capacity, permissions and wall time.
                synchronized (channel.monitor()) {
                    requireLive(userId);
                    checkTime(draft, clock.instant());
                    checkAccess(userId, account);
                    Capacity capacity = manualBuy
                            ? accounts.requireManualBuyCapacity(userId, account.id(), key, order.limitPrice(), initial.maxPrice())
                            : accounts.requireOwnedCapacity(userId, account.id(), key, order.limitPrice(), order.side());
                    var preparedMarket = manualMarket != null ? manualMarket
                            : checks.prepareMarket(userId, account, key, order.limitPrice());
                    channel.prepare().run();
                    requireLive(userId);
                    Market market = preparedMarket.get();
                    checkAccess(userId, account);
                    journal.requireClaim(draft);
                    if (order.side() == Side.BUY && !journal.limitsForClaim(draft).allows(amount))
                        throw new OrderBlock(Reason.BUY_LIMIT, "Buy limit changed");
                    requireLive(userId);
                    Instant dispatch = clock.instant();
                    checkTime(draft, dispatch);
                    checkMarket(market, key, order, dispatch);
                    if (manualBuy && market.maxPrice() != initial.maxPrice())
                        throw new OrderBlock(Reason.PRICE_RANGE, "Upper price changed");
                    checkCapacity(capacity, order, amount, dispatch);
                    dispatching = true;
                    try {
                        decision = channel.send().apply(order);
                    } catch (NotDispatched blocked) {
                        dispatching = false;
                        throw blocked;
                    }
                    if (!order.equals(decision.order())) throw new IllegalStateException("Unexpected decision");
                }
            }
            recording = true;
            journal.record(decision);
            return decision;
        } catch (RuntimeException failure) {
            if (!dispatching) {
                journal.blocked(order.key());
                throw failure;
            }
            org.slf4j.LoggerFactory.getLogger(LiveOrderGuard.class).warn(
                    "Live order UNKNOWN side={} stage={}", order.side(), recording ? "JOURNAL" : "DISPATCH");
            // Even a failed local commit can follow a successful remote submission.
            try {
                journal.unknown(order.key());
            } catch (RuntimeException unavailable) {
                // The durable SUBMITTING claim remains the recovery anchor.
                throw new OutcomeUnknown(null);
            }
            throw new OutcomeUnknown(null);
        }
    }

    private void requireLive(long userId) {
        if (checks.mode() != Mode.LIVE) throw new IllegalStateException("Live orders disabled");
        if (checks.currentUserId() != userId) throw new SecurityException("Session changed");
    }

    private void checkAccess(long userId, BrokerAccount account) {
        Access access = checks.access(userId, account);
        if (access.ownerId() != userId || !access.active() || access.locked())
            throw new SecurityException("Trading unavailable");
    }

    static boolean validAt(Draft draft, Instant now) {
        return !now.isBefore(draft.createdAt()) && now.isBefore(draft.createdAt().plus(LIFETIME))
                && draft.order().tradingDay().equals(now.atZone(SEOUL).toLocalDate());
    }

    private void checkTime(Draft draft, Instant now) {
        if (!validAt(draft, now))
            throw new OrderBlock(Reason.DRAFT_EXPIRED, "Invalid draft time or trading date");
    }

    private boolean fresh(Instant timestamp, Instant now) {
        return !timestamp.isAfter(now) && Duration.between(timestamp, now).compareTo(maxAge) < 0;
    }

    private void checkMarket(Market market, MarketKey key, LimitOrder order, Instant now) {
        boolean trading = switch (key.venue()) {
            case KRX -> market.phase() == MarketPhase.REGULAR;
            case NXT -> market.phase() == MarketPhase.AFTER_HOURS && NxtAfterMarket.active(now);
            case INTEGRATED -> false;
        };
        if (!key.equals(market.key()) || !market.tradingDay() || !trading
                || !now.isBefore(market.sessionEnd()) || !market.liveAndFresh()
                || !fresh(market.quotedAt(), now) || market.lastPrice() <= 0)
            throw new OrderBlock(Reason.MARKET_UNAVAILABLE, "Live market unavailable");
        market.requireLimit(order);
        if (market.minPrice() <= 0 || order.limitPrice() < market.minPrice() || order.limitPrice() > market.maxPrice())
            throw new OrderBlock(Reason.PRICE_RANGE, "Invalid symbol, price or quantity");
    }

    private void checkCapacity(Capacity capacity, LimitOrder order, long amount, Instant now) {
        if (!fresh(capacity.asOf(), now)) throw new OrderBlock(Reason.CAPACITY_STALE, "Invalid capacity timestamp");
        if (order.side() == Side.SELL && checks.requireExactSell() && capacity.sellableQuantity() != order.quantity())
            throw new OrderBlock(Reason.ORDER_STATE_CHANGED);
        boolean sufficient = switch (order.side()) {
            case BUY -> capacity.maxBuyQuantity() >= order.quantity()
                    && capacity.buyingPower().compareTo(BigDecimal.valueOf(amount)) >= 0;
            case SELL -> capacity.sellableQuantity() >= order.quantity();
        };
        if (!sufficient) throw new OrderBlock(order.side() == Side.BUY ? Reason.INSUFFICIENT_BUYING_POWER : Reason.INSUFFICIENT_SELLABLE, "Insufficient capacity");
    }
}
