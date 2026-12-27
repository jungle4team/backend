package com.stock.api.alert;

import com.stock.api.kis.ReplayMarketProvider;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.Policy;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.order.mock.InMemoryMockOrders;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.alert.AlertRoom.*;
import static com.stock.api.alert.AlertRoomTest.row;
import static org.junit.jupiter.api.Assertions.*;

// Each test creates its own alert tables. It must not require a previous test to migrate the users table.
@SpringBootTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none",
        "spring.datasource.hikari.maximum-pool-size=3",
        "spring.datasource.hikari.minimum-idle=0"})
class JdbcAlertStoreTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    private static final MarketKey MARKET = new MarketKey("005930", Venue.KRX, DAY);
    private static final Duration AGE = Duration.ofSeconds(5);
    private static final Rule DROP = new Rule("005930", Venue.KRX, Condition.DROP_PERCENT, null, 100L,
            new BigDecimal("5.00"), null);
    private static final Rule BUY = new Rule("005930", Venue.KRX, Condition.AT_OR_BELOW, 95L, null, null,
            new Reservation(Side.BUY, 105, 2));
    private final String schema = "alerts_test_" + UUID.randomUUID().toString().replace("-", "");
    private final UUID tape = UUID.randomUUID();
    private final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    private final AlertRooms rooms = new AlertRooms();
    @TempDir Path directory;
    @Autowired DataSource database;
    private DataSource source;
    private ReplayMarketProvider feed;
    private InMemoryMockOrders engine;

    @BeforeEach void setup() throws Exception {
        new JdbcTemplate(database).execute("CREATE SCHEMA " + schema);
        source = new DelegatingDataSource(database) {
            @Override public Connection getConnection() throws SQLException {
                var connection = super.getConnection();
                connection.setSchema(schema);
                return connection;
            }
        };
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V7__alerts.sql")).execute(source);
        Files.write(directory.resolve("test.jsonl"), List.of(
                row(0, 0, 0), row(1, 95, 1), row(2, 0, 0), row(3, 94, 2), row(4, 0, 0)));
        openReplay();
    }

    private void openReplay() throws Exception {
        feed = new ReplayMarketProvider(directory.resolve("test.jsonl"), 42, new Policy(5000, 10000, 90000, 12000),
                event -> rooms.market((MarketEvent) event));
        engine = newEngine();
    }

    private InMemoryMockOrders newEngine() {
        var orders = new InMemoryMockOrders(feed.clock(), AGE);
        orders.seed(new Balance(account, 1000, 0, Map.of()));
        return orders;
    }

    @AfterEach void cleanup() {
        rooms.unbind(7);
        if (feed != null) feed.close();
        new JdbcTemplate(database).execute("DROP SCHEMA " + schema + " CASCADE");
    }

    private AlertRoom bind(boolean observer) {
        rooms.unbind(7);
        var room = observer
                ? AlertRoom.observe(42, feed, new VirtualAccount(UUID.randomUUID()), AGE, MARKET, receipt -> false)
                : new AlertRoom(42, feed, account, engine, AGE, () -> true);
        rooms.bind(7, room, source, tape);
        return room;
    }

    @Test void readImmediatelyAfterReplayRestartKeepsFirstServerReadAcrossRebinds() throws Exception {
        var first = bind(true);
        first.save(DROP);
        feed.advance(Duration.ofSeconds(1));
        var original = first.inbox().getFirst();
        assertNull(original.readAt());
        rooms.unbind(7);
        feed.close();
        openReplay();
        var restored = bind(true);
        assertTrue(feed.clock().instant().isBefore(original.at()));
        var read = restored.markRead(original.id());
        assertEquals(original.at(), read.at());
        assertFalse(read.readAt().isBefore(read.at()));
        var later = InstantSource.fixed(read.readAt().plusSeconds(60));
        assertEquals(read, restored.markRead(original.id(), later));
        assertEquals(read, bind(true).inbox().getFirst());
    }

    @Test void readsRespectServerClockWithRecordedEventAsLowerBound() {
        var room = bind(true);
        room.save(DROP);
        room.save(new Rule("005930", Venue.KRX, Condition.AT_OR_BELOW, 95L, null, null, null));
        feed.advance(Duration.ofSeconds(1));
        var notices = room.inbox();
        assertEquals(2, notices.size());
        var at = notices.getFirst().at();
        var earlier = InstantSource.fixed(at.minusSeconds(5));
        var later = InstantSource.fixed(at.plusSeconds(60));
        assertEquals(at, room.markRead(notices.getFirst().id(), earlier).readAt());
        assertEquals(later.instant(), room.markRead(notices.getLast().id(), later).readAt());
    }

    @Test void restoreObserverAcrossEphemeralAccountsAndRecoverActionsAndReadTimestamp() {
        var first = bind(true);
        assertThrows(ResponseStatusException.class, () -> first.save(BUY));
        var id = first.save(DROP).id();
        first.change(id, Action.PAUSE);
        var canceled = first.save(new Rule("005930", Venue.KRX, Condition.AT_OR_ABOVE, 90L, null, null, null));
        first.change(canceled.id(), Action.CANCEL);
        var second = bind(true);
        assertEquals(List.of(Status.PAUSED, Status.CANCELED), second.list().stream().map(AlertView::status).toList());
        second.change(id, Action.RESUME);
        var third = bind(true);
        assertEquals(Status.ACTIVE, third.list().getFirst().status());
        feed.advance(Duration.ofSeconds(1));
        var price = third.inbox().getFirst();
        assertEquals(id, price.alertId());
        var read = third.markRead(price.id());
        assertNotNull(read.readAt());
        assertTrue(bind(false).list().isEmpty());
        var fourth = bind(true);
        feed.advance(Duration.ofSeconds(2));
        assertEquals(List.of(read), fourth.inbox());
        assertEquals(read, fourth.markRead(price.id()));
        assertEquals(Status.TRIGGERED, fourth.list().getFirst().status());
    }

    @Test void reservationReconcilesByOriginalKeyWithoutNewSubmitAndRejectsDuplicateReceipts() {
        bind(false).save(BUY);
        feed.advance(Duration.ofSeconds(1));
        var restored = bind(false);
        assertEquals(Status.OPEN, restored.list().getFirst().status());
        assertEquals(210, engine.balance(account).reservedCash());
        feed.advance(Duration.ofSeconds(2));
        // Rebinding loses the trade lease. The first book predates a fresh trade, so it cannot fill.
        assertEquals(1000, engine.balance(account).cash());
        feed.advance(Duration.ofSeconds(1));
        assertEquals(798, engine.balance(account).cash());
        var fill = restored.inbox().getFirst();
        var another = bind(false);
        rooms.order(engine.find(new Key(account, fill.orderId())).orElseThrow());
        assertEquals(Status.FILLED, another.list().getFirst().status());
        assertEquals(2, another.inbox().size());
        assertEquals(fill, another.inbox().getFirst());
    }

    @Test void aLostEngineDoesNotReleaseOrResubmitAClaimedReservation() {
        bind(false).save(BUY);
        feed.advance(Duration.ofSeconds(1));
        engine = newEngine();
        var restarted = bind(false);
        feed.advance(Duration.ofSeconds(2));
        assertEquals(Status.TRIGGERED, restarted.list().getFirst().status());
        assertEquals(0, engine.balance(account).reservedCash());
        assertEquals(1000, engine.balance(account).cash());
        assertThrows(ResponseStatusException.class, () -> restarted.save(BUY));
        assertEquals(1, restarted.inbox().size());
    }

    @Test void verifiedCumulativeReceiptsDoNotDuplicatePastExecutionsAfterRestart() {
        var order = new LimitOrder(new Key(account, UUID.randomUUID()), "005930", DAY, Side.BUY, 105, 2);
        var at = feed.clock().instant();
        var one = new Execution("one", new Fill(101, 1, at));
        var two = new Execution("two", new Fill(102, 1, at));
        var partial = new Receipt(order, at, State.PARTIALLY_FILLED, List.of(one), Optional.empty());
        var filled = new Receipt(order, at, State.FILLED, List.of(one, two), Optional.empty());
        for (var result : List.of(partial, filled, filled)) {
            rooms.unbind(7);
            var room = AlertRoom.observe(42, feed, account, AGE, MARKET, result::equals);
            rooms.bind(7, room, source, tape);
            rooms.order(result);
        }
        assertEquals(List.of("two","one"), rooms.forUser(7).inbox().stream().map(Notice::executionId).toList());
    }

    @Test void failedPriceWriteRollsBackTheClaimAndAllowsAlphanumericStockCodes() {
        var store = new JdbcAlertStore(source, 7, 42, tape, "MOCK:" + account.id(), DAY);
        var id = UUID.randomUUID();
        var symbol = "0001A0";
        var condition = new Rule(symbol, Venue.KRX, Condition.AT_OR_BELOW, 90L, null, null, null);
        store.save(id, UUID.randomUUID(), condition);
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> store.claim(
                new Notice(UUID.randomUUID(), Kind.PRICE, "invalid", id, null, null,
                        90L, null, null, feed.clock().instant(), null)));
        assertEquals(Status.ACTIVE, store.restore().getFirst().status());
        assertTrue(store.inbox().isEmpty());
        assertTrue(store.claim(new Notice(UUID.randomUUID(), Kind.PRICE, symbol, id, null, null,
                90L, null, null, feed.clock().instant(), null)));
        assertEquals(symbol, store.inbox().getFirst().symbol());
    }

    @Test void concurrentClaimWinsOnceAndOwnerScopeRoomAudienceAreAllIsolated() throws Exception {
        String audience = "MOCK:" + account.id();
        var store = new JdbcAlertStore(source, 7, 42, tape, audience, DAY);
        var id = UUID.randomUUID();
        store.save(id, UUID.randomUUID(), BUY);
        assertThrows(ResponseStatusException.class, () -> store.save(UUID.randomUUID(), UUID.randomUUID(), BUY));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> race = () -> {
                start.await();
                return store.claim(new Notice(UUID.randomUUID(), Kind.PRICE, BUY.symbol(), id, null, null,
                        95L, null, null, feed.clock().instant(), null));
            };
            var first = pool.submit(race);
            var second = pool.submit(race);
            start.countDown();
            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, store.inbox().size());
        var noticeId = store.inbox().getFirst().id();
        for (var isolated : List.of(new JdbcAlertStore(source, 8, 42, tape, audience, DAY),
                new JdbcAlertStore(source, 7, 43, tape, audience, DAY),
                new JdbcAlertStore(source, 7, 42, UUID.randomUUID(), audience, DAY),
                new JdbcAlertStore(source, 7, 42, tape, "MOCK:" + UUID.randomUUID(), DAY),
                new JdbcAlertStore(source, 7, 42, tape, audience, DAY.plusDays(1)))) {
            assertTrue(isolated.restore().isEmpty());
            assertTrue(isolated.inbox().isEmpty());
            assertThrows(ResponseStatusException.class, () -> isolated.read(noticeId, feed.clock().instant()));
        }
        assertNull(store.inbox().getFirst().readAt());
    }
}
