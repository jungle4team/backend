package com.stock.api.kis;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.order.guard.JdbcLiveActions;
import com.stock.api.order.guard.LiveOrderPreview;
import com.stock.api.order.guard.OrderBlock;
import com.stock.api.order.guard.OrderBlock.Reason;
import com.stock.api.order.guard.JdbcLiveActions.Entry;
import com.stock.api.order.guard.LiveOrderGuard.Market;
import com.stock.api.order.guard.LiveOrderGuard.Mode;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.kis.KisOrder.*;
import com.stock.api.order.kis.KisOrderAdapter;
import com.stock.api.order.port.OrderGateway.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.UUID;
import java.util.function.LongConsumer;

/** Server composition for KRX market and change orders. Policy and market data never come from the request. */
public final class KisLiveActions {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(KisLiveActions.class);
    public record Review(UUID id, KisOrder command, String symbol, Side side, long riskPrice, Instant expiresAt) {}
    public record View(Review review, State state, LiveOrderPreview preview, String originalOrderNo) {}

    private final KisLiveOrders.Policy policy;
    private final KisAccountResolver accounts;
    private final JdbcLiveActions journal;
    private final InstantSource clock;
    private final Duration maxAge;
    private final KisAuthenticatedClient reads;
    private final KisOrderChannels channels;

    public KisLiveActions(KisLiveOrders.Policy policy, KisAccountResolver accounts, JdbcLiveActions journal,
                          InstantSource clock, Duration maxAge, KisAuthenticatedClient reads, KisOrderChannels channels) {
        if (!maxAge.isPositive()) throw new IllegalArgumentException("Invalid snapshot age");
        this.policy = policy;
        this.accounts = accounts;
        this.journal = journal;
        this.clock = clock;
        this.maxAge = maxAge;
        this.reads = reads;
        this.channels = channels;
    }

    private long principal() {
        if (policy.mode() != Mode.LIVE) throw new IllegalStateException("Live orders disabled");
        long user = policy.currentUserId();
        if (user <= 0) throw new SecurityException("Authentication required");
        return user;
    }

    private BrokerAccount authorize(long user, KisOrder command) {
        if (user != principal()) throw new SecurityException("Session changed");
        var account = (BrokerAccount) command.key().account();
        accounts.requireOwnedAccount(user, account.id());
        if (policy.tradingLocked(user, account)) throw new SecurityException("Trading locked");
        return account;
    }

    private static View view(Entry entry) {
        return new View(new Review(entry.id(), entry.command(), entry.symbol(), entry.side(), entry.riskPrice(),
                entry.createdAt().plus(Duration.ofMinutes(5))), entry.state(), entry.preview(),
                entry.originalReference() == null ? null : entry.originalReference().orderNumber());
    }

    public View find(UUID id) {
        long user = principal();
        var entry = journal.find(user, id).orElseThrow(() -> new SecurityException("Unknown order"));
        accounts.requireOwnedAccount(user, ((BrokerAccount) entry.command().key().account()).id());
        return view(entry);
    }

    private static long limit(KisOrder command) {
        return command instanceof Revise revision && revision.price() instanceof Limit price ? price.won() : 0;
    }

    private java.util.function.Supplier<Market> prepareForCommand(long user, BrokerAccount account, MarketKey key, KisOrder command) {
        if (limit(command) == 0)
            return policy.prepareMarketPrice(user, account, key);
        return policy.prepareMarket(user, account, key, limit(command));
    }

    private Runnable prepareCancellation(long user, BrokerAccount account, MarketKey key) {
        var session = policy.prepareCancellation(user, account, key);
        return () -> {
            var window = session.get();
            var now = clock.instant();
            if (window == null || key.venue() != MarketKey.Venue.KRX || !key.equals(window.key())
                    || !now.isBefore(window.sessionEnd()) || !fresh(window.sampledAt(), now))
                throw new OrderBlock(Reason.CANCEL_SESSION_UNAVAILABLE);
        };
    }

    public View draft(KisOrder command) {
        return draft(command, false);
    }

    public View draftForReview(KisOrder command) {
        return draft(command, true);
    }

    private View draft(KisOrder command, boolean includePreview) {
        long user = principal();
        var account = authorize(user, command);
        if (command instanceof Cash cash && cash.price() instanceof Limit)
            throw new IllegalArgumentException("Use the limit order service");
        String symbol;
        Side side;
        if (command instanceof Cash cash) {
            symbol = cash.symbol();
            side = cash.side();
        } else {
            var parent = journal.find(user, ((Change) command).original())
                    .orElseThrow(() -> new SecurityException("Unknown original"));
            if (parent.command().venue() != command.venue()) throw new IllegalStateException("Wrong parent venue");
            symbol = parent.symbol();
            side = parent.side();
        }
        var key = new MarketKey(symbol, MarketKey.Venue.KRX, command.tradingDay());
        if (command instanceof Cancel) {
            prepareCancellation(user, account, key).run();
            authorize(user, command);
            return view(journal.draft(user, command, 0, clock.instant(), LiveOrderPreview.NONE));
        }
        Market market = prepareForCommand(user, account, key, command).get();
        long risk = limit(command) > 0 ? limit(command) : market.maxPrice();
        checkMarket(market, key, command, risk, clock.instant());
        var preview = LiveOrderPreview.NONE;
        if (includePreview) {
            var balance = reads.executeRead(user, account.id(), new KisReadRequest.Balance());
            authorize(user, command);
            checkMarket(market, key, command, risk, clock.instant());
            long price = limit(command) > 0 ? limit(command) : market.lastPrice();
            preview = LiveOrderPreview.estimate(balance, symbol, side, command.quantity(), price);
        }
        return view(journal.draft(user, command, risk, clock.instant(), preview));
    }

    public View submit(Review reviewed, boolean confirmed) {
        long user = principal();
        var draft = journal.find(user, reviewed.id()).orElseThrow(() -> new SecurityException("Unknown order"));
        KisOrder command = draft.command();
        if (!confirmed || !view(draft).review().equals(reviewed) || draft.state() != State.DRAFT
                || command instanceof Cash cash && cash.price() instanceof Limit)
            throw new IllegalStateException("Review the order");
        var account = authorize(user, command);
        var key = new MarketKey(draft.symbol(), MarketKey.Venue.KRX, command.tradingDay());
        var cancelCheck = command instanceof Cancel ? prepareCancellation(user, account, key) : null;
        if (cancelCheck != null) cancelCheck.run();
        else checkMarket(prepareForCommand(user, account, key, command).get(), key, command, draft.riskPrice(), clock.instant());
        if (!journal.claim(draft, clock.instant())) throw new IllegalStateException("Order unavailable");
        class Dispatch {
            boolean started;
            String stage = "PARENT";
            LongConsumer prepare(Entry parent) {
                authorize(user, command);
                journal.requireClaim(draft, clock.instant());
                var sampledAt = requireCapacity(draft, parent, account, key);
                var preparedMarket = cancelCheck == null ? prepareForCommand(user, account, key, command) : null;
                stage = "BROKER_CAPACITY_OR_PERMIT";
                return possible -> {
                    stage = "FINAL_AUTHORIZATION";
                    var market = preparedMarket == null ? null : preparedMarket.get();
                    authorize(user, command);
                    stage = "PARENT_RECHECK";
                    journal.requireDispatch(draft, clock.instant(), possible);
                    if (principal() != user) throw new SecurityException("Session changed");
                    var now = clock.instant();
                    if (now.isBefore(draft.createdAt()) || !now.isBefore(reviewed.expiresAt()))
                        throw new IllegalStateException("Draft expired");
                    stage = "SESSION_RECHECK";
                    if (cancelCheck != null) cancelCheck.run();
                    else checkMarket(market, key, command, draft.riskPrice(), now);
                    if (!fresh(sampledAt, now)) throw new IllegalStateException("Stale order capacity");
                    stage = "HANDOFF";
                    started = true;
                };
            }
        }
        var dispatch = new Dispatch();
        try {
            Entry parent = command instanceof Change change ? journal.find(user, change.original()).orElseThrow() : null;
            long remaining = parent == null ? 0 : journal.remaining(parent, draft);
            KisOrderAdapter.Result result;
            try {
                result = channels.dispatchClaimed(user, command, draft.originalReference(), remaining,
                        () -> dispatch.prepare(parent));
            } catch (NotDispatched blocked) {
                dispatch.started = false;
                throw blocked;
            }
            journal.record(draft, result);
        } catch (RuntimeException failure) {
            if (!dispatch.started) {
                if (command instanceof Cancel)
                    log.warn("KIS cancel blocked stage={} type={}", dispatch.stage, failure.getClass().getSimpleName());
                journal.blocked(draft);
                throw failure;
            }
            try {
                journal.unknown(draft);
            } catch (RuntimeException unavailable) {
                // SUBMITTING remains durable and cannot be submitted again.
                throw new OutcomeUnknown(null);
            }
            throw new OutcomeUnknown(null);
        }
        return find(draft.id());
    }

    // The adapter still checks the exact parent reference and psbl_qty for every change.
    // Start the age window before any broker read, including changes with no extra cash requirement.
    private Instant requireCapacity(Entry draft, Entry parent, BrokerAccount account, MarketKey key) {
        var started = clock.instant();
        var command = draft.command();
        if (command instanceof Cancel) return started;
        if (draft.side() == Side.SELL) {
            if (command instanceof Revise) return started;
            var capacity = new KisOrderCapacity(reads, clock).requireOwnedCapacity(
                    draft.userId(), account.id(), key, draft.riskPrice(), Side.SELL);
            if (policy.requireExactSell() && capacity.sellableQuantity() != command.quantity())
                throw new OrderBlock(Reason.ORDER_STATE_CHANGED);
            if (capacity.sellableQuantity() < command.quantity())
                throw new IllegalStateException("Insufficient sellable shares");
            return capacity.asOf();
        }

        // A market risk bound is not proof of cash reserved at that price. Credit only a known limit.
        long reserved = 0;
        if (command instanceof Revise) {
            Price original = switch (parent.command()) {
                case Cash cash -> cash.price();
                case Revise revision -> revision.price();
                case Cancel ignored -> throw new IllegalStateException("Invalid original order");
            };
            if (original instanceof Limit price) reserved = price.won();
        }
        long extra = Math.multiplyExact(command.quantity(), Math.max(0, draft.riskPrice() - reserved));
        if (extra == 0) return started;

        // nrcvb_buy_qty is the number of *new* shares. A revision only funds the extra won.
        var buy = reads.executeRead(draft.userId(), account.id(), new KisReadRequest.BuyableAmount(key.symbol()));
        if (!key.symbol().equals(buy.symbol()) || buy.buyableAmountKrw().compareTo(BigDecimal.valueOf(extra)) < 0
                || (reserved == 0 && buy.buyableQuantity() < command.quantity()))
            throw new IllegalStateException("Insufficient purchase capacity");
        return started;
    }

    private boolean fresh(Instant observed, Instant now) {
        return !observed.isAfter(now) && Duration.between(observed, now).compareTo(maxAge) < 0;
    }

    private void checkMarket(Market market, MarketKey key, KisOrder command, long risk, Instant now) {
        if (!key.equals(market.key()) || !market.tradingDay() || market.phase() != MarketPhase.REGULAR
                || !now.isBefore(market.sessionEnd()) || !market.liveAndFresh() || !fresh(market.quotedAt(), now)
                || market.lastPrice() <= 0)
            throw new IllegalStateException("Market unavailable");
        if (!market.allowed() || command.quantity() > market.maxQuantity())
            throw new IllegalStateException("Market unavailable");
        if (market.minPrice() <= 0 || risk < market.minPrice() || risk > market.maxPrice()
                || (limit(command) == 0 ? risk != market.maxPrice() :
                    market.tickSize() <= 0 || risk % market.tickSize() != 0))
            throw new IllegalStateException("Invalid price or changed daily bound");
    }
}
