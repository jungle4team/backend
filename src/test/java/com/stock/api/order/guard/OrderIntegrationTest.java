package com.stock.api.order.guard;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.order.application.OrderDraft;
import com.stock.api.order.application.OrderJournal;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.guard.LiveOrderGuard.*;
import com.stock.api.order.guard.LiveOrderSender.*;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.kis.KisOrderAdapter;
import com.stock.api.order.kis.KisOrderTransport;
import com.stock.api.order.kis.KisOrderTransport.*;
import com.stock.api.order.kis.KisReconciliation;
import com.stock.api.order.mock.InMemoryMockOrders;
import com.stock.api.order.port.AccountReader.Capacity;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real service and adapters. Only server state, persistence and external I/O are substitutes. */
class OrderIntegrationTest implements Checks, LiveOrderJournal, KisOrderTransport {
    private static final Instant NOW = Instant.parse("2026-12-24T01:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    private static final BuyLimits LIMITS = new BuyLimits(1000, 5000, 10, false);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final BrokerAccount account = new BrokerAccount(7);
    private final Draft draft = draft(Side.BUY);
    private final Map<Key, State> claims = new ConcurrentHashMap<>();
    private final Map<Key, Decision> recorded = new ConcurrentHashMap<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger reads = new AtomicInteger();
    private Mode mode = Mode.LIVE;
    private Runnable onCapacity = () -> {};
    private Supplier<Response> reply = () -> new Response("0", "OK", "06010", "0000000001");
    private final KisOrderAdapter adapter = adapter();
    private final LiveOrderGuard guard = guard(adapter);

    private Draft draft(Side side) {
        var order = new LimitOrder(new Key(account, UUID.randomUUID()), "005930", DAY, side, 100, 3);
        return new Draft(UUID.randomUUID(), 1, order, NOW);
    }

    private KisOrderAdapter adapter() {
        return new KisOrderAdapter(account, clock, this, Set.of("DENIED"));
    }

    private LiveOrderGuard guard(KisOrderAdapter broker) {
        return new LiveOrderGuard(clock, Duration.ofSeconds(3), this, (user, id, market, price) -> {
            assertTrue(Thread.holdsLock(broker));
            reads.incrementAndGet();
            onCapacity.run();
            return new Capacity(BigDecimal.valueOf(300), 3, 3, NOW);
        }, this, selected -> new Channel(account, broker, order -> {
            var result = broker.submit(new KisOrder.Cash(order));
            return switch (result) {
                case KisOrderAdapter.Accepted(var ref) -> {
                    if (!ref.account().equals(selected) || !ref.tradingDay().equals(order.tradingDay()))
                        throw new OutcomeUnknown(null);
                    yield new Accepted(order, ref.branch(), ref.orderNumber());
                }
                case KisOrderAdapter.Rejected(var code) -> new Rejected(order, code);
                // Lookup evidence has no REST refusal code. Only the recovery path may apply it.
                case KisOrderAdapter.ConfirmedRejection ignored -> throw new OutcomeUnknown(null);
                case KisOrderAdapter.Unknown ignored -> throw new OutcomeUnknown(null);
            };
        }));
    }

    public Mode mode() { return mode; }
    public long currentUserId() { return 1; }
    public Access access(long id, BrokerAccount selected) { return new Access(1, true, false); }
    public Market market(long id, BrokerAccount selected, MarketKey key, long price) {
        return new Market(key, true, MarketPhase.REGULAR, NOW.plusSeconds(60), true, NOW,
                100, true, 70, 130, 5, 10);
    }
    public BuyLimits buyLimits(long id, MarketKey key) { return LIMITS; }
    public BuyLimits limitsForClaim(Draft current) { return LIMITS; }
    public boolean claim(Draft current, Instant now) {
        return claims.putIfAbsent(current.order().key(), State.SUBMITTING) == null;
    }
    public void requireClaim(Draft current) { assertEquals(State.SUBMITTING, claims.get(current.order().key())); }
    public void blocked(Key key) { claims.replace(key, State.SUBMITTING, State.REJECTED); }
    public void unknown(Key key) { claims.replace(key, State.SUBMITTING, State.UNKNOWN); }
    public void record(Decision decision) { recorded.put(decision.order().key(), decision); }
    public Available available(Reference original) { throw new AssertionError("Unexpected change"); }
    public Response send(Request request) {
        requests.add(request);
        return reply.get();
    }

    private Decision submit(Draft current) { return guard.submit(1, current, current.order(), true); }

    @ParameterizedTest @EnumSource(Side.class)
    void reviewedCashOrderReachesTransportExactlyOnce(Side side) {
        var current = draft(side);
        var order = current.order();
        var accepted = new Accepted(order, "06010", "0000000001");
        assertEquals(accepted, submit(current));
        assertEquals(accepted, recorded.get(order.key()));
        assertEquals(order.key(), adapter.findKey(new Reference(account, DAY, "06010", "0000000001")).orElseThrow());
        assertThrows(IllegalStateException.class, () -> submit(current));
        assertEquals(1, requests.size());
        var request = requests.getFirst();
        assertEquals(account, request.account());
        assertEquals(side == Side.BUY ? "TTTC0012U" : "TTTC0011U", request.trId());
        assertEquals("00", request.fields().get("ORD_DVSN"));
        assertEquals("100", request.fields().get("ORD_UNPR"));
        assertEquals("3", request.fields().get("ORD_QTY"));
        assertEquals(order.symbol(), request.fields().get("PDNO"));
    }

    @Test void sameAccountCannotReenterDuringCapacityRead() {
        var nested = draft(Side.SELL);
        onCapacity = () -> {
            onCapacity = () -> {};
            assertThrows(IllegalStateException.class, () -> submit(nested));
        };
        assertInstanceOf(Accepted.class, submit(draft));
        assertEquals(1, reads.get());
        assertEquals(1, requests.size());
        assertTrue(adapter.find(nested.order().key()).isEmpty());
    }

    @Test void transportCallbackCannotCreatePhantomUnknown() {
        var nested = draft(Side.SELL);
        reply = () -> {
            assertThrows(IllegalStateException.class, () -> submit(nested));
            return new Response("0", "OK", "06010", "0000000001");
        };
        assertInstanceOf(Accepted.class, submit(draft));
        assertEquals(State.REJECTED, claims.get(nested.order().key()));
        assertTrue(adapter.find(nested.order().key()).isEmpty());
        assertEquals(1, requests.size());
    }

    @Test void sharedClaimStopsConcurrentSubmissionAcrossAdapters() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        reply = () -> {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new AssertionError(e); }
            return new Response("0", "OK", "06010", "0000000001");
        };
        var second = guard(adapter());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> submit(draft));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () -> second.submit(1, draft, draft.order(), true));
            } finally {
                release.countDown();
            }
            assertInstanceOf(Accepted.class, first.get(5, TimeUnit.SECONDS));
        }
        assertEquals(1, reads.get());
        assertEquals(1, requests.size());
    }

    @Test void duplicateBrokerReferenceIsNotRecordedForSecondOrder() {
        assertInstanceOf(Accepted.class, submit(draft));
        var other = draft(Side.SELL);
        assertThrows(OutcomeUnknown.class, () -> submit(other));
        assertEquals(State.UNKNOWN, claims.get(other.order().key()));
        assertFalse(recorded.containsKey(other.order().key()));
        assertThrows(IllegalStateException.class, () -> submit(other));
        assertEquals(2, requests.size());
    }

    @Test void lostReplyCannotBeResubmittedEvenWithFreshAdapter() {
        reply = () -> { throw new IllegalStateException("lost response"); };
        assertThrows(OutcomeUnknown.class, () -> submit(draft));
        assertEquals(KisOrderAdapter.Unknown.INSTANCE, adapter.find(draft.order().key()).orElseThrow());
        assertEquals(State.UNKNOWN, claims.get(draft.order().key()));
        var restarted = guard(adapter());
        assertThrows(IllegalStateException.class, () -> restarted.submit(1, draft, draft.order(), true));
        assertEquals(1, requests.size());
    }

    @Test void confirmedRejectionAfterLostReplyDoesNotReopenTheSubmissionKey() {
        reply = () -> null;
        assertThrows(OutcomeUnknown.class, () -> submit(draft));
        var order = draft.order();
        var ref = new Reference(account, DAY, "06010", "0000000001");
        var lookup = adapter.beginReconciliation(new KisOrder.Cash(order), ref);
        var denied = new KisReconciliation.Snapshot(ref, Optional.empty(), order.symbol(), order.side(),
                order.quantity(), 0, 0, 0, order.quantity());
        assertEquals(new KisOrderAdapter.ConfirmedRejection(ref),
                adapter.reconcile(lookup, new KisReconciliation(denied, Optional.empty())));
        assertThrows(IllegalStateException.class, () -> submit(draft));
        assertEquals(1, reads.get());
        assertEquals(1, requests.size());
        assertTrue(recorded.isEmpty());
    }

    @Test void explicitRefusalConsumesKey() {
        reply = () -> new Response("1", "DENIED", null, null);
        assertEquals(new Rejected(draft.order(), "DENIED"), submit(draft));
        assertThrows(IllegalStateException.class, () -> submit(draft));
        assertEquals(1, requests.size());
    }

    @Test void virtualServiceAndReplayNeverReachBrokerEvenWithSameClientId() {
        var owner = new VirtualOrderService.Owner(1, new VirtualAccount(UUID.randomUUID()));
        var access = mock(VirtualOrderService.Access.class);
        when(access.requireOwner()).thenReturn(owner);
        var journal = mock(OrderJournal.class);
        var virtual = new InMemoryMockOrders(clock, Duration.ofSeconds(3));
        virtual.seed(new Balance(owner.account(), 300, 0, Map.of()));
        var service = new VirtualOrderService(access, clock, clock, journal, virtual, virtual);
        var terms = new OrderDraft.Terms(draft.order().key().clientOrderId(), "005930", Side.BUY, 100, 3);
        when(journal.create(any())).thenAnswer(i -> new OrderJournal.Entry(i.getArgument(0), State.DRAFT, null, false));
        var entry = service.draft(terms);
        var id = entry.draft().id();
        when(journal.get(id)).thenReturn(entry);
        when(journal.claim(id, NOW)).thenReturn(true);
        when(journal.record(eq(id), any(), eq(Optional.empty()))).thenAnswer(i ->
                new OrderJournal.Entry(entry.draft(), State.OPEN, i.getArgument(1), false));
        assertEquals(State.OPEN, service.submit(id, terms, true).receipt().state());
        assertEquals(0, virtual.balance(owner.account()).availableCash());
        var wrong = new Draft(id, 1, entry.draft().order(), NOW);
        assertThrows(SecurityException.class, () -> submit(wrong));
        mode = Mode.REPLAY;
        assertThrows(IllegalStateException.class, () -> submit(draft));
        assertEquals(0, reads.get());
        assertTrue(requests.isEmpty());
        assertTrue(claims.isEmpty());
        mode = Mode.LIVE;
        assertInstanceOf(Accepted.class, submit(draft));
        assertEquals(1, requests.size());
    }
}
