package com.stock.api.order.guard;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.order.guard.LiveOrderGuard.*;
import com.stock.api.order.guard.LiveOrderSender.*;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.kis.KisOrderAdapter;
import com.stock.api.order.kis.KisOrderTransport.Reference;
import com.stock.api.order.port.AccountReader.Capacity;
import com.stock.api.order.port.OrderGateway.*;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.junit.jupiter.api.Assertions.*;

// Each test loads V5 into a private schema without the application's JPA tables.
@SpringBootTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none",
        "spring.datasource.hikari.maximum-pool-size=3", "spring.datasource.hikari.minimum-idle=1",
        "spring.datasource.hikari.schema=public"})
class JdbcLiveOrderJournalTest {
    private static final Instant NOW = Instant.parse("2026-12-24T01:00:00.999999987Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    private static final MarketKey MARKET = new MarketKey("005930", MarketKey.Venue.KRX, DAY);
    private static final BrokerAccount ACCOUNT = new BrokerAccount(7);
    private final String schema = "live_order_test_" + UUID.randomUUID().toString().replace("-", "");
    @Autowired DataSource database;
    private DataSource isolated;
    private JdbcTemplate db;
    private JdbcLiveOrderJournal journal;

    @BeforeEach void setup() {
        new JdbcTemplate(database).execute("CREATE SCHEMA " + schema);
        isolated = new DelegatingDataSource(database) {
            @Override public Connection getConnection() throws SQLException {
                Connection c = super.getConnection();
                c.setSchema(schema);
                return c;
            }
        };
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V5__live_orders.sql"),
                new ClassPathResource("db/migration/V6__live_executions.sql"),
                new ClassPathResource("db/migration/V10__live_order_actions.sql"),
                new ClassPathResource("db/migration/V11__live_order_preview.sql"),
                new ClassPathResource("db/migration/V15__live_change_baseline.sql"),
                new ClassPathResource("db/migration/V16__pending_execution_notices.sql"),
                new ClassPathResource("db/migration/V17__live_order_venue.sql"),
                new ClassPathResource("db/migration/V20__execution_fill_amount.sql"),
                new ClassPathResource("db/migration/V29__preserve_daily_buy_budget.sql")).execute(isolated);
        db = new JdbcTemplate(isolated);
        journal = new JdbcLiveOrderJournal(isolated);
    }

    @AfterEach void cleanup() {
        new JdbcTemplate(database).execute("DROP SCHEMA " + schema + " CASCADE");
    }

    private Draft save(BrokerAccount account, Side side) {
        var order = new LimitOrder(new Key(account, UUID.randomUUID()), MARKET.symbol(), DAY, side, 100, 3);
        return journal.saveDraft(1, account, new Draft(UUID.randomUUID(), 1, order, NOW));
    }

    private List<String> events(Draft draft) {
        return db.queryForList("SELECT event_type FROM live_order_events WHERE order_id=? ORDER BY id", String.class, draft.id());
    }

    @Test void marketReservesTheSharedBudgetWithoutInventingALimitAndClaimsOnlyOnce() throws Exception {
        var actions = new JdbcLiveActions(isolated);
        var key = new Key(ACCOUNT, UUID.randomUUID());
        var order = new KisOrder.Cash(key, DAY, MARKET.symbol(), Side.BUY, KisOrder.Market.INSTANCE, 2);
        var draft = actions.draft(1, order, 110, NOW);
        assertEquals(NOW, draft.createdAt());
        assertEquals(draft, actions.draft(1, order, 110, NOW.plusSeconds(1)));
        assertTrue(actions.find(2, key).isEmpty());
        assertTrue(journal.find(1, key).isEmpty());
        assertNull(db.queryForObject("SELECT limit_price FROM live_orders WHERE id=?", Long.class, draft.id()));
        assertThrows(IllegalStateException.class, () -> actions.draft(1, order, 111, NOW));
        assertFalse(actions.claim(draft, NOW));
        journal.setBuyLimits(1, DAY, 500, 500, 2, false);
        assertFalse(actions.claim(draft, NOW.plusSeconds(300)));
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> claim = () -> new JdbcLiveActions(isolated).claim(draft, NOW);
            var results = pool.invokeAll(List.of(claim, claim));
            assertNotEquals(results.getFirst().get(), results.getLast().get());
        }
        actions.requireClaim(draft, NOW);
        assertFalse(journal.claim(save(ACCOUNT, Side.BUY), NOW));
        actions.unknown(draft);
        actions.blocked(draft);
        var restart = new JdbcLiveActions(isolated);
        assertEquals(State.UNKNOWN, restart.find(1, key).orElseThrow().state());
        assertFalse(restart.claim(draft, NOW));
        assertThrows(IllegalStateException.class, () -> restart.requireClaim(draft, NOW));
        var reference = new Reference(ACCOUNT, DAY, "00012", "0000000001");
        restart.record(draft, new KisOrderAdapter.Accepted(reference));
        assertEquals(reference, actions.find(1, draft.id()).orElseThrow().reference());
    }

    @ParameterizedTest
    @CsvSource({"CANCEL,", "REVISE,95"})
    void pendingAndAcceptedCancellationsCannotBecomeParents(String kind, Long limit) {
        var original = save(ACCOUNT, Side.SELL);
        assertTrue(journal.claim(original, NOW));
        journal.record(new Accepted(original.order(), "00012", "0000000001"));
        var actions = new JdbcLiveActions(isolated);
        var parentKey = new Key(ACCOUNT, UUID.randomUUID());
        var cancel = new KisOrder.Cancel(parentKey, DAY, original.order().key(), 2);
        var parent = actions.draft(1, cancel, 0, NOW);
        assertTrue(actions.claim(parent, NOW));
        var childKey = new Key(ACCOUNT, UUID.randomUUID());
        KisOrder.Change child = limit == null ? new KisOrder.Cancel(childKey, DAY, parentKey, 1)
                : new KisOrder.Revise(childKey, DAY, parentKey, new KisOrder.Limit(limit), 1);
        long riskPrice = limit == null ? 0 : limit;
        for (var state : List.of(State.SUBMITTING, State.OPEN)) {
            if (state == State.OPEN) {
                actions.record(parent, new KisOrderAdapter.Accepted(new Reference(ACCOUNT, DAY, "00012", "0000000002")));
            }
            var current = actions.find(1, parentKey).orElseThrow();
            assertEquals(state, current.state());
            assertEquals(0, actions.remaining(current));
            assertThrows(IllegalStateException.class, () -> actions.draft(1, child, riskPrice, NOW));
            assertTrue(actions.find(1, childKey).isEmpty());
        }

        // V10 checks the parent scope but allows rows written outside the order service to point at CANCEL.
        UUID injected = UUID.randomUUID();
        db.update("""
                INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,
                                         quantity,limit_price,created_at,state,action_kind,original_id)
                SELECT ?,user_id,account_id,?,trading_day,symbol,side,1,?,created_at,'DRAFT',?,id
                FROM live_orders WHERE id=?
                """, injected, childKey.clientOrderId(), limit, kind, parent.id());
        var bad = actions.find(1, injected).orElseThrow();
        assertEquals(child, bad.command());
        assertThrows(IllegalStateException.class, () -> actions.claim(bad, NOW));
        assertEquals(State.DRAFT, actions.find(1, injected).orElseThrow().state());
        db.update("UPDATE live_orders SET state='SUBMITTING' WHERE id=?", injected);
        var submitting = actions.find(1, injected).orElseThrow();
        assertThrows(IllegalStateException.class, () -> actions.requireDispatch(submitting, NOW, 1));
    }

    @Test void changedOrdersUseTheConfirmedParentScopeAndReserveOnlyUnfilledQuantity() {
        var original = save(ACCOUNT, Side.SELL);
        var parentKey = original.order().key();
        var revision = new KisOrder.Revise(new Key(ACCOUNT, UUID.randomUUID()), DAY, parentKey, new KisOrder.Limit(95), 1);
        var cancel = new KisOrder.Cancel(new Key(ACCOUNT, UUID.randomUUID()), DAY, parentKey, 2);
        var actions = new JdbcLiveActions(isolated);
        assertThrows(IllegalStateException.class, () -> actions.draft(1, revision, 95, NOW));
        assertTrue(journal.claim(original, NOW));
        journal.record(new Accepted(original.order(), "00012", "0000000001"));
        var parent = actions.find(1, parentKey).orElseThrow();
        assertEquals(3, actions.remaining(parent));
        assertThrows(SecurityException.class, () -> actions.draft(2, cancel, 0, NOW));
        db.update("UPDATE live_orders SET state='PARTIALLY_FILLED' WHERE id=?", original.id());
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state)
                VALUES (?,1,2,0,0,'PARTIALLY_FILLED')
                """, original.id());
        var change = actions.draft(1, revision, 95, NOW);
        var competing = actions.draft(1, cancel, 0, NOW);
        assertEquals(parent.reference(), change.originalReference());
        assertEquals(Side.SELL, change.side());
        assertEquals(MARKET.symbol(), change.symbol());
        assertTrue(actions.claim(change, NOW));
        actions.requireClaim(change, NOW);
        assertEquals(2, actions.remaining(parent, change));
        assertEquals(0, actions.remaining(parent));
        assertThrows(IllegalStateException.class, () -> actions.claim(competing, NOW));
        actions.record(change, new KisOrderAdapter.Accepted(new Reference(ACCOUNT, DAY, "00012", "0000000002")));
        var restart = new JdbcLiveActions(isolated);
        assertEquals(1, restart.remaining(parent));
        assertThrows(IllegalStateException.class, () -> restart.claim(competing, NOW));
        var corrected = restart.find(1, revision.key()).orElseThrow();
        assertEquals(1, restart.remaining(corrected));
        var retry = new KisOrder.Cancel(new Key(ACCOUNT, UUID.randomUUID()), DAY, revision.key(), 1);
        var child = restart.draft(1, retry, 0, NOW);
        assertEquals(corrected.reference(), child.originalReference());
        assertTrue(restart.claim(child, NOW));
        restart.record(child, new KisOrderAdapter.Rejected("REJECTED"));
        assertEquals(1, restart.remaining(corrected));
        var another = new KisOrder.Cancel(new Key(ACCOUNT, UUID.randomUUID()), DAY, revision.key(), 1);
        var unknown = restart.draft(1, another, 0, NOW);
        assertTrue(restart.claim(unknown, NOW));
        restart.unknown(unknown);
        assertEquals(0, actions.remaining(corrected));
        assertFalse(actions.claim(unknown, NOW));
    }

    @Test void previousLocalChangeCannotHideBehindAnExternalCancellationWhileTheDailyRowLags() {
        var original = save(ACCOUNT, Side.SELL);
        var key = original.order().key();
        assertTrue(journal.claim(original, NOW));
        journal.record(new Accepted(original.order(), "00012", "0000000001"));
        var actions = new JdbcLiveActions(isolated);
        var parent = actions.find(1, key).orElseThrow();
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state)
                VALUES (?,0,2,1,0,'OPEN')
                """, original.id());
        var first = actions.draft(1, new KisOrder.Cancel(new Key(ACCOUNT, UUID.randomUUID()), DAY, key, 1), 0, NOW);
        assertTrue(actions.claim(first, NOW));
        actions.requireDispatch(first, NOW, 2);
        assertThrows(IllegalStateException.class, () -> actions.requireDispatch(first, NOW, 2));
        assertEquals(1L, db.queryForObject("SELECT parent_canceled_before FROM live_orders WHERE id=?",
                Long.class, first.id()));
        actions.record(first, new KisOrderAdapter.Accepted(new Reference(ACCOUNT, DAY, "00012", "0000000002")));
        assertEquals(1, actions.remaining(parent));

        var second = actions.draft(1, new KisOrder.Cancel(new Key(ACCOUNT, UUID.randomUUID()), DAY, key, 1), 0, NOW);
        assertTrue(actions.claim(second, NOW));
        actions.requireDispatch(second, NOW, 1);
        // The daily row now includes the first cancellation. It cannot retroactively prove the second.
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state)
                VALUES (?,0,1,2,0,'OPEN')
                """, original.id());
        var restarted = new JdbcLiveActions(isolated);
        assertFalse(restarted.claim(second, NOW));
        assertThrows(IllegalStateException.class, () -> restarted.requireDispatch(second, NOW, 1));
        assertNull(db.queryForObject("SELECT parent_canceled_before FROM live_orders WHERE id=?", Long.class, second.id()));
        actions.unknown(second);
        assertEquals(0, actions.remaining(parent));
    }

    @Test void lowerCapacityCannotBeReplacedByAConfirmedZeroAfterRestart() {
        var original = save(ACCOUNT, Side.SELL);
        assertTrue(journal.claim(original, NOW));
        journal.record(new Accepted(original.order(), "00012", "0000000001"));
        var actions = new JdbcLiveActions(isolated);
        var cancel = new KisOrder.Cancel(new Key(ACCOUNT, UUID.randomUUID()), DAY, original.order().key(), 1);
        var change = actions.draft(1, cancel, 0, NOW);
        assertTrue(actions.claim(change, NOW));
        assertThrows(IllegalStateException.class, () -> actions.requireDispatch(change, NOW, 0));
        actions.requireDispatch(change, NOW, 2);
        var restarted = new JdbcLiveActions(isolated);
        assertThrows(IllegalStateException.class, () -> restarted.requireDispatch(change, NOW, 2));
        assertThrows(IllegalStateException.class, () -> restarted.requireDispatch(change, NOW, 3));
        assertNull(db.queryForObject("SELECT parent_canceled_before FROM live_orders WHERE id=?", Long.class, change.id()));
    }

    @Test void postgresAcceptsSixCharacterAlphanumericSymbolsForOrdersAndBlocks() {
        var draft = save(ACCOUNT, Side.BUY);
        assertEquals(1, db.update("UPDATE live_orders SET symbol='0001A0' WHERE id=?", draft.id()));
        journal.setBuyLimits(1, DAY, 300, 300, 1, false);
        journal.setBuyBlocked(1, DAY, "0001A0", true);
        assertEquals("0001A0", db.queryForObject("SELECT symbol FROM live_buy_blocks", String.class));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> db.update("UPDATE live_orders SET symbol='0001a0' WHERE id=?", draft.id()));
    }

    @Test void onlyExactServerDraftCanBeClaimedAndRetriesDoNotRenewIt() {
        var draft = save(ACCOUNT, Side.SELL);
        var key = draft.order().key();
        assertEquals(draft, journal.find(1, draft.id()).orElseThrow().draft());
        assertEquals(draft, journal.find(1, key).orElseThrow().draft());
        assertTrue(journal.find(2, draft.id()).isEmpty());
        assertTrue(journal.find(2, key).isEmpty());
        assertThrows(SecurityException.class, () -> journal.saveDraft(2, ACCOUNT, draft));
        assertThrows(SecurityException.class, () -> journal.saveDraft(1, new BrokerAccount(8), draft));
        assertThrows(SecurityException.class, () -> journal.find(1, new Key(new VirtualAccount(UUID.randomUUID()), key.clientOrderId())));
        var retry = new Draft(UUID.randomUUID(), 1, draft.order(), NOW.plusSeconds(1));
        assertEquals(draft, journal.saveDraft(1, ACCOUNT, retry));
        var changed = new Draft(draft.id(), 1, new LimitOrder(key, MARKET.symbol(), DAY, Side.SELL, 101, 3), NOW);
        assertThrows(IllegalStateException.class, () -> journal.saveDraft(1, ACCOUNT, changed));
        assertFalse(journal.claim(retry, NOW.plusSeconds(1)));
        assertFalse(journal.claim(changed, NOW));
        assertFalse(journal.claim(new Draft(draft.id(), 2, draft.order(), NOW), NOW));
        assertFalse(journal.claim(draft, NOW.minusNanos(1)));
        assertFalse(journal.claim(draft, NOW.plusSeconds(300)));
        assertTrue(journal.claim(draft, NOW.plusSeconds(300).minusNanos(1)));
        assertThrows(IllegalStateException.class, () -> journal.requireClaim(changed));
        assertFalse(new JdbcLiveOrderJournal(isolated).claim(draft, NOW));
        assertEquals(List.of("DRAFT","INVALID_TIME","INVALID_TIME","SUBMITTING","DUPLICATE_CLAIM"), events(draft));
    }

    private int race(List<Draft> submissions) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(submissions.size())) {
            var futures = new ArrayList<Future<Boolean>>();
            for (var draft : submissions) futures.add(pool.submit(() -> {
                start.await();
                return new JdbcLiveOrderJournal(isolated).claim(draft, NOW);
            }));
            start.countDown();
            int accepted = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) accepted++;
            return accepted;
        }
    }

    @Test void oneKeyAndOneDailyBudgetAreSharedAcrossConcurrentJournalInstances() throws Exception {
        var first = save(ACCOUNT, Side.BUY);
        var second = save(new BrokerAccount(8), Side.BUY);
        var third = save(new BrokerAccount(9), Side.BUY);
        assertFalse(journal.claim(first, NOW));
        journal.setBuyLimits(1, DAY, 300, 600, 10, false);
        assertEquals(1, race(Collections.nCopies(4, first)));
        assertEquals(1, race(List.of(second, third)));
        assertEquals(new BuyLimits(300, 0, 8, false), journal.buyLimits(1, MARKET));
        assertEquals(new BuyLimits(300, 300, 9, false), journal.limitsForClaim(first));
        journal.blocked(first.order().key());
        assertEquals(new BuyLimits(300, 300, 9, false), journal.buyLimits(1, MARKET));
        assertFalse(journal.claim(first, NOW));
        assertThrows(IllegalStateException.class, () -> journal.limitsForClaim(first));
        journal.setBuyLimits(1, DAY, 300, 900, 1, false);
        assertEquals(0, race(List.of(second, third)));
        assertEquals(0, journal.buyLimits(1, MARKET).ordersRemaining());
    }

    @Test void unknownIsDurableAndOnlyExplicitRefusalReleasesItsReservation() {
        journal.setBuyLimits(1, DAY, 300, 300, 1, false);
        var draft = save(ACCOUNT, Side.BUY);
        var key = draft.order().key();
        assertTrue(journal.claim(draft, NOW));
        journal.unknown(key);
        var restarted = new JdbcLiveOrderJournal(isolated);
        restarted.blocked(key);
        assertFalse(restarted.claim(draft, NOW));
        assertEquals(State.UNKNOWN, restarted.find(1, key).orElseThrow().state());
        assertFalse(restarted.claim(save(ACCOUNT, Side.BUY), NOW));
        assertThrows(IllegalStateException.class, () -> restarted.requireClaim(draft));
        restarted.record(new Rejected(draft.order(), "DENIED"));
        restarted.unknown(key);
        assertEquals("DENIED", restarted.find(1, key).orElseThrow().rejectionCode());
        assertEquals(300, restarted.buyLimits(1, MARKET).dailyRemaining());
        assertFalse(restarted.claim(draft, NOW));
        assertEquals(List.of("DRAFT","SUBMITTING","UNKNOWN","DUPLICATE_CLAIM","REJECTED","DUPLICATE_CLAIM"), events(draft));
    }

    @Test void uniqueAcceptanceSurvivesLateResponsesAndExecutionUpdates() {
        var draft = save(ACCOUNT, Side.SELL);
        var other = save(ACCOUNT, Side.SELL);
        assertTrue(journal.claim(draft, NOW));
        assertTrue(journal.claim(other, NOW));
        var accepted = new Accepted(draft.order(), "00123", "0000000001");
        journal.record(accepted);
        journal.record(accepted);
        var entry = journal.find(1, draft.id()).orElseThrow();
        assertEquals(State.OPEN, entry.state());
        assertEquals("00123", entry.brokerBranch());
        assertEquals("0000000001", entry.brokerOrderNo());
        assertThrows(DuplicateKeyException.class, () ->
                journal.record(new Accepted(other.order(), accepted.branch(), accepted.orderNumber())));
        journal.unknown(other.order().key());
        assertEquals(State.UNKNOWN, journal.find(1, other.id()).orElseThrow().state());
        for (var state : List.of(State.PARTIALLY_FILLED, State.FILLED, State.CANCELED, State.REJECTED)) {
            db.update("UPDATE live_orders SET state=? WHERE id=?", state.name(), draft.id());
            journal.unknown(draft.order().key());
            journal.blocked(draft.order().key());
            journal.record(accepted);
            assertEquals(state, journal.find(1, draft.id()).orElseThrow().state());
        }
        assertEquals(List.of("DRAFT", "SUBMITTING", "OPEN"), events(draft));
    }

    @Test void guardRechecksLatestPolicyAfterCapacityAndNeverRetransmitsUnknown() {
        journal.setBuyLimits(1, DAY, 300, 300, 1, false);
        var first = save(ACCOUNT, Side.BUY);
        var second = save(ACCOUNT, Side.BUY);
        var calls = new AtomicInteger();
        var reads = new AtomicInteger();
        var checks = new Checks() {
            public Mode mode() { return Mode.LIVE; }
            public long currentUserId() { return 1; }
            public Access access(long id, BrokerAccount account) { return new Access(1, true, false); }
            public BuyLimits buyLimits(long id, MarketKey key) { return journal.buyLimits(id, key); }
            public Market market(long id, BrokerAccount account, MarketKey key, long price) {
                return new Market(key, true, MarketPhase.REGULAR, NOW.plusSeconds(60), true, NOW,
                        100, true, 70, 130, 5, 10);
            }
        };
        var guard = new LiveOrderGuard(Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(3), checks,
                (user, id, market, price) -> {
                    if (reads.incrementAndGet() == 1) journal.setBuyBlocked(user, DAY, market.symbol(), true);
                    return new Capacity(BigDecimal.valueOf(300), 3, 3, NOW);
                }, journal, account -> new Channel(account, this, order -> {
                    calls.incrementAndGet();
                    assertEquals(State.SUBMITTING, new JdbcLiveOrderJournal(isolated).find(1, order.key()).orElseThrow().state());
                    throw new OutcomeUnknown(null);
                }));
        assertThrows(IllegalStateException.class, () -> guard.submit(1, first, first.order(), true));
        assertEquals(0, calls.get());
        assertEquals(List.of("DRAFT", "SUBMITTING", "BLOCKED"), events(first));
        journal.setBuyBlocked(1, DAY, MARKET.symbol(), false);
        journal.setBuyLimits(1, DAY, 300, 300, 1, true);
        assertThrows(IllegalStateException.class, () -> guard.submit(1, second, second.order(), true));
        journal.setBuyLimits(1, DAY, 300, 300, 1, false);
        assertThrows(OutcomeUnknown.class, () -> guard.submit(1, second, second.order(), true));
        journal.setBuyLimits(1, DAY, 300, 600, 2, false);
        assertThrows(IllegalStateException.class, () -> guard.submit(1, second, second.order(), true));
        assertEquals(1, calls.get());
        assertEquals(State.UNKNOWN, journal.find(1, second.id()).orElseThrow().state());
    }
}
