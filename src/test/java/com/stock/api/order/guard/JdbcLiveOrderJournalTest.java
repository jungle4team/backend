package com.stock.api.order.guard;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.order.guard.LiveOrderGuard.*;
import com.stock.api.order.guard.LiveOrderSender.*;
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
        "spring.datasource.hikari.maximum-pool-size=3", "spring.datasource.hikari.schema=public"})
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
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V5__live_orders.sql")).execute(isolated);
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
