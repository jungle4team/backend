package com.stock.api.order.guard;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.order.guard.LiveOrderGuard.*;
import com.stock.api.order.port.AccountReader.Capacity;
import com.stock.api.order.guard.LiveOrderSender.*;
import com.stock.api.order.port.OrderGateway.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class LiveOrderGuardTest implements Checks, LiveOrderJournal, LiveOrderSender {
    private static final Instant NOW = Instant.parse("2026-12-24T01:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    private final Key key = new Key(new BrokerAccount(7), UUID.randomUUID());
    private final LimitOrder buy = new LimitOrder(key, "005930", DAY, Side.BUY, 100, 10);
    private final Draft draft = draft(buy);
    private final ConcurrentMap<Key, State> states = new ConcurrentHashMap<>();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger sends = new AtomicInteger();
    private final AtomicInteger checks = new AtomicInteger();
    private final Object monitor = new Object();
    private final ConcurrentMap<Key, Decision> decisions = new ConcurrentHashMap<>();
    private long principal = 1;
    private boolean failRecord, failUnknown;
    private Runnable onChannel = () -> {};
    private BrokerAccount boundAccount;
    private Mode mode = Mode.LIVE;
    private Access access = new Access(1, true, false);
    private BuyLimits limits = new BuyLimits(1000, 1000, 1, false);
    private Capacity capacity = new Capacity(BigDecimal.valueOf(1000), 10, 10, NOW);
    private Runnable duringRead = () -> {};
    private Function<LimitOrder, Decision> response = this::accept;
    private MarketPhase phase = MarketPhase.REGULAR;
    private boolean tradingDay = true, live = true, allowed = true;
    private Instant quoted = NOW, close = NOW.plusSeconds(60);
    private long last = 100, tick = 5, maxQuantity = 10, min = 70, max = 130;
    private MarketKey marketKey = new MarketKey("005930", MarketKey.Venue.KRX, DAY);
    private Instant now = NOW;
    private final InstantSource clock = () -> now;
    private final AtomicInteger reservations = new AtomicInteger();
    private final LiveOrderGuard guard = guard(this);

    private boolean manual;
    @Override public boolean manualLimits() { return manual; }
    private int snapshots, evaluations;
    @Override public java.util.function.Supplier<Market> prepareMarket(long user, BrokerAccount account, MarketKey key, long price) {
        snapshots++;
        return () -> { evaluations++; return market(user, account, key, price); };
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void manualUsesOneSnapshotAndRechecksAtDispatch(boolean expires) {
        manual = true;
        var buy = new LimitOrder(key, "005930", DAY, Side.BUY, 100, 1);
        var draft = draft(buy);
        if (expires) {
            duringRead = () -> now = now.plusSeconds(3);
            assertThrows(IllegalStateException.class, () -> guard.submit(1,draft,buy,true));
        } else assertInstanceOf(Accepted.class, guard.submit(1,draft,buy,true));
        assertEquals(1,snapshots);
        assertEquals(2,evaluations);
        assertEquals(expires ? 0 : 1,sends.get());
    }

    private LiveOrderGuard guard(Checks source) {
        return new LiveOrderGuard(clock, Duration.ofSeconds(3), source, (user, account, market, price) -> {
            reads.incrementAndGet();
            assertEquals(1L, user);
            assertTrue(account == 7 || account == 8);
            assertEquals(marketKey, market);
            assertEquals(100, price);
            duringRead.run();
            return capacity;
        }, this, this);
    }

    private Draft draft(LimitOrder order) { return new Draft(UUID.randomUUID(), 1, order, NOW); }
    private Decision accept(LimitOrder order) {
        return new Accepted(order, "00001", "0000000001");
    }

    public long currentUserId() { return principal; }
    public Mode mode() { return mode; }
    public Access access(long user, BrokerAccount account) { checks.incrementAndGet(); return access; }
    public BuyLimits buyLimits(long user, MarketKey market) {
        return remaining(null);
    }
    private BuyLimits remaining(Key exclude) {
        long pending = states.entrySet().stream()
                .filter(e -> e.getValue() == State.SUBMITTING && !e.getKey().equals(exclude)).count();
        return new BuyLimits(limits.perOrder(), limits.dailyRemaining() - pending * 1000,
                limits.ordersRemaining() - pending, limits.lossLimitReached());
    }
    public Market market(long user, BrokerAccount account, MarketKey market, long price) {
        return new Market(marketKey, tradingDay, phase, close, live, quoted, last, allowed, min, max, tick, maxQuantity);
    }
    public boolean claim(Draft draft, Instant now) {
        if (states.putIfAbsent(draft.order().key(), State.SUBMITTING) != null) return false;
        if (draft.order().side() == Side.BUY) reservations.incrementAndGet();
        return true;
    }
    public BuyLimits limitsForClaim(Draft draft) {
        assertEquals(State.SUBMITTING, states.get(draft.order().key()));
        assertEquals(Side.BUY, draft.order().side());
        return remaining(draft.order().key());
    }
    public void requireClaim(Draft draft) {
        if (states.get(draft.order().key()) != State.SUBMITTING) throw new IllegalStateException("Lost claim");
    }
    public void blocked(Key key) { states.replace(key, State.SUBMITTING, State.REJECTED); }
    public void unknown(Key key) {
        if (failUnknown) throw new IllegalStateException();
        if (!decisions.containsKey(key)) states.replace(key, State.SUBMITTING, State.UNKNOWN);
    }
    public void record(Decision decision) {
        if (failRecord) throw new IllegalStateException();
        decisions.put(decision.order().key(), decision);
        if (decision instanceof Rejected) states.put(decision.order().key(), State.REJECTED);
    }
    public Channel channel(BrokerAccount account) {
        onChannel.run();
        Object lock = account.id() == 7 ? monitor : this;
        return new Channel(boundAccount == null ? account : boundAccount, lock, order -> {
            assertTrue(Thread.holdsLock(lock));
            return submit(order);
        });
    }
    private Decision submit(LimitOrder order) {
        sends.incrementAndGet();
        assertEquals(State.SUBMITTING, states.get(order.key()));
        return response.apply(order);
    }

    private Decision send() { return guard.submit(1, draft, buy, true); }
    private void blocked() {
        assertThrows(IllegalStateException.class, this::send);
        assertEquals(0, sends.get());
    }

    @Test void disabledByDefault() {
        Checks defaults = new Checks() {
            public long currentUserId() { throw new AssertionError(); }
            public Access access(long id, BrokerAccount account) { throw new AssertionError(); }
            public BuyLimits buyLimits(long id, MarketKey market) { throw new AssertionError(); }
            public Market market(long id, BrokerAccount account, MarketKey key, long price) { throw new AssertionError(); }
        };
        assertThrows(IllegalStateException.class, () -> guard(defaults).submit(1, draft, buy, true));
        assertEquals(0, reads.get());
        assertEquals(0, sends.get());
    }

    @ParameterizedTest @EnumSource(value = Mode.class, names = "LIVE", mode = EnumSource.Mode.EXCLUDE)
    void simulatedModesNeverTouchLiveDependencies(Mode serverMode) {
        mode = serverMode;
        blocked();
        assertEquals(0, checks.get() + reads.get());
        assertTrue(states.isEmpty());
    }

    @Test void virtualAccountCannotReachLiveMode() {
        var virtual = new LimitOrder(new Key(new VirtualAccount(UUID.randomUUID()), key.clientOrderId()),
                "005930", DAY, Side.BUY, 100, 10);
        assertThrows(SecurityException.class, () -> guard.submit(1, draft(virtual), virtual, true));
        assertEquals(0, checks.get() + reads.get() + sends.get());
    }

    @Test void onlyOwnerCanConfirmExactlyReviewedTerms() {
        assertThrows(SecurityException.class, () -> guard.submit(2, draft, buy, true));
        assertThrows(IllegalStateException.class, () -> guard.submit(1, draft, buy, false));
        for (var changed : List.of(
                new LimitOrder(key, "000660", DAY, Side.BUY, 100, 10),
                new LimitOrder(key, "005930", DAY, Side.SELL, 100, 10),
                new LimitOrder(key, "005930", DAY, Side.BUY, 105, 10),
                new LimitOrder(key, "005930", DAY, Side.BUY, 100, 9),
                new LimitOrder(key, "005930", DAY.plusDays(1), Side.BUY, 100, 10),
                new LimitOrder(new Key(new BrokerAccount(8), key.clientOrderId()), "005930", DAY, Side.BUY, 100, 10)))
            assertThrows(IllegalStateException.class, () -> guard.submit(1, draft, changed, true));
        assertEquals(0, reads.get() + sends.get());
    }

    @ParameterizedTest @ValueSource(longs = {-1, 300, 301})
    void expiryUsesServerTime(long age) {
        var old = new Draft(draft.id(), 1, buy, NOW.minusSeconds(age));
        assertThrows(IllegalStateException.class, () -> guard.submit(1, old, buy, true));
        assertEquals(0, reads.get() + sends.get());
    }

    @Test void accountMustStillBeActiveUnlockedAndOwned() {
        for (var invalid : List.of(new Access(2, true, false), new Access(1, false, false), new Access(1, true, true))) {
            access = invalid;
            assertThrows(SecurityException.class, this::send);
        }
        assertEquals(0, reads.get() + sends.get());
    }

    @ParameterizedTest @EnumSource(value = MarketPhase.class, names = "REGULAR", mode = EnumSource.Mode.EXCLUDE)
    void nonRegularPhasesIncludingIndicativeOrViAreBlocked(MarketPhase observed) {
        phase = observed;
        blocked();
        assertEquals(0, reads.get());
    }

    @Test void requiresMatchingFreshLiveMarketAndOpenSession() {
        tradingDay = false; blocked(); tradingDay = true;
        live = false; blocked(); live = true;
        quoted = NOW.minusSeconds(3); blocked();
        quoted = NOW.plusMillis(1); blocked(); quoted = NOW;
        last = 0; blocked(); last = 100;
        close = NOW; blocked(); close = NOW.plusSeconds(1);
        marketKey = new MarketKey("005930", MarketKey.Venue.NXT, DAY); blocked();
        assertEquals(0, reads.get());
    }

    @Test void symbolPriceQuantityAndBuyLimitsCheckedBeforeCapacity() {
        allowed = false; blocked(); allowed = true;
        tick = 3; blocked(); tick = 5;
        min = 101; blocked(); min = 70;
        max = 99; blocked(); max = 130;
        maxQuantity = 9; blocked(); maxQuantity = 10;
        for (var invalid : List.of(new BuyLimits(999, 1000, 1, false), new BuyLimits(1000, 999, 1, false),
                new BuyLimits(1000, 1000, 0, false), new BuyLimits(1000, 1000, 1, true))) {
            limits = invalid;
            blocked();
        }
        assertEquals(0, reads.get());
    }

    @Test void amountCannotWrapAround() {
        var huge = new LimitOrder(key, "005930", DAY, Side.BUY, Long.MAX_VALUE, 2);
        assertThrows(ArithmeticException.class, () -> guard.submit(1, draft(huge), huge, true));
        assertEquals(0, reads.get() + sends.get());
    }

    @ParameterizedTest @ValueSource(strings = {"cash", "quantity", "stale", "future", "timeout", "halt", "replay"})
    void capacityAndMarketMustStillBeValid(String failure) {
        switch (failure) {
            case "cash" -> capacity = new Capacity(new BigDecimal("999.99"), 10, 10, NOW);
            case "quantity" -> capacity = new Capacity(BigDecimal.valueOf(1000), 9, 10, NOW);
            case "stale" -> capacity = new Capacity(BigDecimal.valueOf(1000), 10, 10, NOW.minusSeconds(3));
            case "future" -> capacity = new Capacity(BigDecimal.valueOf(1000), 10, 10, NOW.plusSeconds(1));
            case "timeout" -> duringRead = () -> { throw new IllegalStateException(); };
            case "halt" -> duringRead = () -> phase = MarketPhase.HALTED;
            case "replay" -> duringRead = () -> mode = Mode.REPLAY;
        }
        blocked();
        assertEquals(State.REJECTED, states.get(key));
    }

    @ParameterizedTest @ValueSource(strings = {"loss", "daily", "count", "order", "lock", "symbol"})
    void changesDuringCapacityLookupBlockSubmission(String change) {
        duringRead = () -> {
            switch (change) {
                case "loss" -> limits = new BuyLimits(1000, 1000, 1, true);
                case "daily" -> limits = new BuyLimits(1000, 999, 1, false);
                case "count" -> limits = new BuyLimits(1000, 1000, 0, false);
                case "order" -> limits = new BuyLimits(999, 1000, 1, false);
                case "lock" -> access = new Access(1, true, true);
                case "symbol" -> allowed = false;
            }
        };
        if (change.equals("lock")) assertThrows(SecurityException.class, this::send);
        else blocked();
        assertEquals(State.REJECTED, states.get(key));
        assertEquals(1, reservations.get());
        assertEquals(0, sends.get());
    }

    @Test void exactRemainingBudgetIsReservedOnlyOnce() {
        duringRead = () -> {
            assertEquals(1, reservations.get());
            assertEquals(0, buyLimits(1, marketKey).ordersRemaining());
            assertEquals(0, buyLimits(1, marketKey).dailyRemaining());
        };
        assertEquals(accept(buy), send());
        assertEquals(1, reservations.get());
        assertEquals(1, sends.get());
    }

    @Test void draftCanExpireDuringCapacityLookup() {
        var expiring = new Draft(draft.id(), 1, buy, NOW.minusSeconds(299));
        duringRead = () -> now = NOW.plusSeconds(1);
        assertThrows(IllegalStateException.class, () -> guard.submit(1, expiring, buy, true));
        assertEquals(State.REJECTED, states.get(key));
        assertEquals(0, sends.get());
    }

    @Test void ownerChangeDuringLookupStopsDispatch() {
        duringRead = () -> access = new Access(2, true, false);
        assertThrows(SecurityException.class, this::send);
        assertEquals(0, sends.get());
    }

    @ParameterizedTest @ValueSource(longs = {9, 10})
    void sellsDependOnSellableSharesEvenWhenBuyLimitsExhausted(long shares) {
        limits = new BuyLimits(0, 0, 0, true);
        capacity = new Capacity(BigDecimal.ZERO, 0, shares, NOW);
        var sell = new LimitOrder(key, "005930", DAY, Side.SELL, 100, 10);
        var sale = draft(sell);
        if (shares == 10) assertEquals(accept(sell), guard.submit(1, sale, sell, true));
        else assertThrows(IllegalStateException.class, () -> guard.submit(1, sale, sell, true));
        assertEquals(shares == 10 ? 1 : 0, sends.get());
    }

    @ParameterizedTest @ValueSource(strings = {"timeout", "unexpected", "mismatch"})
    void ambiguousResultsRemainClaimedAcrossInstances(String reason) {
        response = order -> switch (reason) {
            case "timeout" -> throw new OutcomeUnknown(new TimeoutException());
            case "unexpected" -> throw new IllegalStateException();
            default -> accept(new LimitOrder(key, "005930", DAY, Side.BUY, 100, 9));
        };
        assertThrows(OutcomeUnknown.class, this::send);
        assertEquals(State.UNKNOWN, states.get(key));
        assertThrows(IllegalStateException.class, () -> guard(this).submit(1, draft, buy, true));
        assertEquals(1, sends.get());
        assertEquals(1, reads.get());
    }

    @Test void inFlightKeyIsExclusiveButAnotherAccountProceeds() throws Exception {
        limits = new BuyLimits(1000, 2000, 2, false);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        response = order -> {
            if (order.key().equals(key)) {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            }
            return accept(order);
        };
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(this::send);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, this::send);
                var other = new LimitOrder(new Key(new BrokerAccount(8), UUID.randomUUID()), "005930", DAY, Side.BUY, 100, 10);
                assertEquals(accept(other), guard.submit(1, draft(other), other, true));
            } finally {
                release.countDown();
            }
            assertEquals(accept(buy), first.get());
        }
        assertThrows(IllegalStateException.class, this::send);
        assertEquals(2, sends.get());
        assertEquals(2, reads.get());
    }

    @Test void changedPrincipalCannotUsePreviousOwnersStillActiveAccount() {
        duringRead = () -> principal = 2;
        assertThrows(SecurityException.class, this::send);
        assertEquals(0, sends.get());
    }

    @Test void wrongAdapterCannotReceiveAnOrder() {
        boundAccount = new BrokerAccount(8);
        assertThrows(SecurityException.class, this::send);
        assertEquals(0, reads.get() + sends.get());
    }

    @Test void reentrantSubmissionIsBlockedBeforeCapacityAndDoesNotPoisonTheAccount() {
        synchronized (monitor) {
            blocked();
        }
        assertEquals(State.REJECTED, states.get(key));
        assertEquals(0, reads.get());
        var next = new LimitOrder(new Key(key.account(), UUID.randomUUID()), "005930", DAY, Side.BUY, 100, 10);
        assertEquals(accept(next), guard.submit(1, draft(next), next, true));
        assertEquals(1, sends.get());
    }

    @Test void waitingForAnotherSubmissionCanExpireTheDraft() throws Exception {
        var resolved = new CountDownLatch(1);
        onChannel = resolved::countDown;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Decision> pending;
            synchronized (monitor) {
                pending = executor.submit(this::send);
                assertTrue(resolved.await(5, TimeUnit.SECONDS));
                now = NOW.plusSeconds(300);
            }
            var failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
        }
        assertEquals(0, reads.get() + sends.get());
    }

    @ParameterizedTest @EnumSource(Side.class)
    void lostClaimNeverDispatchesOrReleasesUnknown(Side side) {
        var order = new LimitOrder(key, "005930", DAY, side, 100, 10);
        duringRead = () -> states.put(key, State.UNKNOWN);
        assertThrows(IllegalStateException.class, () -> guard.submit(1, draft(order), order, true));
        assertEquals(State.UNKNOWN, states.get(key));
        assertEquals(0, sends.get());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void recordingFailureCannotTriggerResubmission(boolean storageUnavailable) {
        limits = new BuyLimits(1000, 2000, 2, false);
        failRecord = true;
        failUnknown = storageUnavailable;
        assertThrows(OutcomeUnknown.class, this::send);
        assertEquals(storageUnavailable ? State.SUBMITTING : State.UNKNOWN, states.get(key));
        assertThrows(IllegalStateException.class, () -> guard(this).submit(1, draft, buy, true));
        assertEquals(1, sends.get());
    }

    @Test void acceptanceOnlyRecordsReferenceAndKeepsKeyReserved() {
        limits = new BuyLimits(1000, 2000, 2, false);
        assertEquals(accept(buy), send());
        assertEquals(accept(buy), decisions.get(key));
        assertEquals(State.SUBMITTING, states.get(key));
        assertThrows(IllegalStateException.class, this::send);
        assertEquals(1, sends.get());
    }

    @Test void ambiguousReferenceCannotBeStoredAsAcceptance() {
        response = order -> new Accepted(order, "00001", "0000000000");
        assertThrows(OutcomeUnknown.class, this::send);
        assertEquals(State.UNKNOWN, states.get(key));
        assertTrue(decisions.isEmpty());
        assertThrows(IllegalStateException.class, this::send);
        assertEquals(1, sends.get());
    }

    @Test void refusalAlsoConsumesKey() {
        response = order -> new Rejected(order, "REFUSED");
        assertInstanceOf(Rejected.class, send());
        assertThrows(IllegalStateException.class, this::send);
        assertEquals(1, sends.get());
    }
}
