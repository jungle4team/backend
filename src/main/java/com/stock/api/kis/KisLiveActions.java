package com.stock.api.kis;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.order.guard.JdbcLiveActions;
import com.stock.api.order.guard.LiveOrderPreview;
import com.stock.api.order.guard.JdbcLiveActions.Entry;
import com.stock.api.order.guard.LiveOrderGuard.Market;
import com.stock.api.order.guard.LiveOrderGuard.Mode;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.kis.KisOrder.*;
import com.stock.api.order.port.AccountReader.Capacity;
import com.stock.api.order.port.OrderGateway.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.UUID;
import java.util.function.LongConsumer;

/** Server composition for KRX market and change orders. Policy and market data never come from the request. */
public final class KisLiveActions {
    public record Review(UUID id, KisOrder command, String symbol, Side side, long riskPrice, Instant expiresAt) {}
    public record View(Review review, State state, LiveOrderPreview preview) {}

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
                entry.createdAt().plus(Duration.ofMinutes(5))), entry.state(), entry.preview());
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
        if (!(command instanceof Cancel) && limit(command) == 0)
            return policy.prepareMarketPrice(user, account, key);
        return policy.prepareMarket(user, account, key, limit(command));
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
            symbol = parent.symbol();
            side = parent.side();
        }
        var key = new MarketKey(symbol, MarketKey.Venue.KRX, command.tradingDay());
        Market market = prepareForCommand(user, account, key, command).get();
        long risk = command instanceof Cancel ? 0 : limit(command) > 0 ? limit(command) : market.maxPrice();
        checkMarket(market, key, command, risk, clock.instant());
        var preview = LiveOrderPreview.NONE;
        if (includePreview && !(command instanceof Cancel)) {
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
        checkMarket(prepareForCommand(user, account, key, command).get(), key, command, draft.riskPrice(), clock.instant());
        if (!journal.claim(draft, clock.instant())) throw new IllegalStateException("Order unavailable");
        class Dispatch {
            boolean started;
            LongConsumer prepare() {
                authorize(user, command);
                journal.requireClaim(draft, clock.instant());
                var capacity = capacity(draft, account, key);
                var preparedMarket = prepareForCommand(user, account, key, command);
                return possible -> {
                    var market = preparedMarket.get();
                    authorize(user, command);
                    journal.requireDispatch(draft, clock.instant(), possible);
                    if (principal() != user) throw new SecurityException("Session changed");
                    var now = clock.instant();
                    if (now.isBefore(draft.createdAt()) || !now.isBefore(reviewed.expiresAt()))
                        throw new IllegalStateException("Draft expired");
                    checkMarket(market, key, command, draft.riskPrice(), now);
                    if (!(command instanceof Cancel)) checkCapacity(capacity, draft, now);
                    started = true;
                };
            }
        }
        var dispatch = new Dispatch();
        try {
            long remaining = command instanceof Change change
                    ? journal.remaining(journal.find(user, change.original()).orElseThrow(), draft) : 0;
            var result = channels.dispatchClaimed(user, command, draft.originalReference(), remaining, dispatch::prepare);
            journal.record(draft, result);
        } catch (RuntimeException failure) {
            if (!dispatch.started) {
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

    private Capacity capacity(Entry draft, BrokerAccount account, MarketKey key) {
        if (draft.command() instanceof Cancel) return null;
        if (draft.side() == Side.SELL || limit(draft.command()) > 0)
            return new KisOrderCapacity(reads, clock).requireOwnedCapacity(draft.userId(), account.id(), key,
                    draft.riskPrice(), draft.side());
        var started = clock.instant();
        var buy = reads.executeRead(draft.userId(), account.id(), new KisReadRequest.BuyableAmount(key.symbol()));
        if (!key.symbol().equals(buy.symbol())) throw new IllegalStateException("Wrong market capacity");
        return new Capacity(buy.buyableAmountKrw(), buy.buyableQuantity(), 0, started);
    }

    private boolean fresh(Instant observed, Instant now) {
        return !observed.isAfter(now) && Duration.between(observed, now).compareTo(maxAge) < 0;
    }

    private void checkCapacity(Capacity capacity, Entry draft, Instant now) {
        long qty = draft.command().quantity();
        if (!fresh(capacity.asOf(), now) || (draft.side() == Side.SELL ? capacity.sellableQuantity() < qty :
                capacity.maxBuyQuantity() < qty ||
                capacity.buyingPower().compareTo(BigDecimal.valueOf(Math.multiplyExact(qty, draft.riskPrice()))) < 0))
            throw new IllegalStateException("Insufficient or stale capacity");
    }

    private void checkMarket(Market market, MarketKey key, KisOrder command, long risk, Instant now) {
        if (!key.equals(market.key()) || !market.tradingDay() || market.phase() != MarketPhase.REGULAR
                || !now.isBefore(market.sessionEnd()) || !market.liveAndFresh() || !fresh(market.quotedAt(), now)
                || market.lastPrice() <= 0 || !market.allowed() || command.quantity() > market.maxQuantity())
            throw new IllegalStateException("Market unavailable");
        if (command instanceof Cancel) return;
        if (market.minPrice() <= 0 || risk < market.minPrice() || risk > market.maxPrice()
                || (limit(command) == 0 ? risk != market.maxPrice() :
                    market.tickSize() <= 0 || risk % market.tickSize() != 0))
            throw new IllegalStateException("Invalid price or changed daily bound");
    }
}
