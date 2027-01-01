package com.stock.api.order.persistence;

import com.stock.api.market.model.OrderBook;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.stream.*;
import com.stock.api.order.application.OrderDraft;
import com.stock.api.order.mock.MockOrderClient;
import com.stock.api.order.mock.MockOrderServer;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.mock.InMemoryMockOrders;
import com.stock.api.order.port.OrderGateway;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

// 가상 주문 전용 스키마만 사용하는 JDBC 테스트는 회원 테이블 생성 순서에 의존하지 않는다.
@SpringBootTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none"})
class JdbcOrderJournalTest {
    @Autowired DataSource database;
    private final String schema = "order_test_" + UUID.randomUUID().toString().replace("-", "");
    private final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    private final OrderDraft.Terms terms = new OrderDraft.Terms(UUID.randomUUID(), "005930", Side.BUY, 100, 3);
    private DataSource isolated;
    private JdbcOrderJournal journal;

    @BeforeEach void setup() {
        new JdbcTemplate(database).execute("CREATE SCHEMA " + schema);
        isolated = new DelegatingDataSource(database) {
            @Override public Connection getConnection() throws SQLException {
                Connection c = super.getConnection();
                c.setSchema(schema);
                return c;
            }
        };
        new ResourceDatabasePopulator(new ClassPathResource("db/order/virtual_orders.sql")).execute(isolated);
        journal = new JdbcOrderJournal(isolated);
    }

    @AfterEach void cleanup() {
        new JdbcTemplate(database).execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test void httpReceiptLossAndPartialCancelSurviveRestartWithoutLeakingHistory() throws Exception {
        var access = mock(VirtualOrderService.Access.class);
        when(access.requireOwner()).thenReturn(new VirtualOrderService.Owner(1, account));
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(OPEN);
        var market = mock(MarketDataProvider.class);
        when(market.clock()).thenReturn(clock);
        when(market.source()).thenReturn(MarketDataProvider.Source.REPLAY);
        when(market.acquire(any())).thenAnswer(i -> new TestLease(i.getArgument(0)));
        var books = new SubscriptionKey(42L, SAMSUNG, Channel.BOOK, market.source());
        var token = UUID.randomUUID().toString();
        try (var server = new MockOrderServer(0, token, market, 42L, new Balance(account, 300, 0, Map.of()));
             var client = new MockOrderClient(server.port(), token)) {
            OrderGateway gateway = spy(client);
            doAnswer(call -> {
                call.callRealMethod();
                throw new OutcomeUnknown(new java.io.IOException("response lost"));
            }).when(gateway).submit(any());
            List<State> published = new ArrayList<>();
            var service = new VirtualOrderService(access, clock, clock, journal, gateway, client, receipt -> {
                assertEquals(receipt, journal.existing(receipt.order().key()).orElseThrow().receipt());
                published.add(receipt.state());
            });
            var id = service.draft(terms).draft().id();
            assertEquals(List.of(), service.events(id));
            assertEquals(State.OPEN, service.submit(id, terms, true).state());
            assertEquals(State.OPEN, service.submit(id, terms, true).state());
            when(clock.instant()).thenReturn(OPEN.plusSeconds(1));
            var asks = new ArrayList<OrderBook.Level>();
            var bids = new ArrayList<OrderBook.Level>();
            for (int i = 0; i < 10; i++) {
                asks.add(new OrderBook.Level(100 + i, 1));
                bids.add(new OrderBook.Level(99 - i, 1));
            }
            var book = new OrderBook("005930", LocalTime.of(9, 0, 1), asks, bids,
                    10, 10, 0, 0, 0, "0", "2", LIVE.phase());
            server.onBook(new MarketEvent.Book(books, 1, clock.instant(), LIVE, book));
            assertEquals(State.PARTIALLY_FILLED, service.find(id).state());
            assertEquals(200, client.balance(account).reservedCash());
            assertEquals(State.CANCELED, service.cancel(id).state());
            assertEquals(1, service.cancel(id).receipt().filledQuantity());
            assertEquals(200, client.balance(account).availableCash());
            verify(gateway).submit(any());
            verify(gateway).cancel(any());
            assertEquals(List.of(State.OPEN, State.PARTIALLY_FILLED, State.CANCELED), published);
            var history = service.events(id);
            assertEquals(history, new JdbcOrderJournal(isolated).events(id));
            assertEquals(List.of(State.UNKNOWN, State.OPEN, State.PARTIALLY_FILLED, State.CANCELED),
                    history.stream().map(e -> e.state()).toList());
            assertEquals(List.of(1L, 2L, 3L, 4L), history.stream().map(e -> e.sequence()).toList());
            when(access.requireOwner()).thenReturn(new VirtualOrderService.Owner(2, account));
            assertThrows(SecurityException.class, () -> service.events(id));
        }
    }

    @Test void concurrentSubmitClaimsOneOrderAndReservesCashOnce() throws Exception {
        var access = mock(VirtualOrderService.Access.class);
        when(access.requireOwner()).thenReturn(new VirtualOrderService.Owner(1, account));
        var clock = Clock.fixed(OPEN, KST);
        var engine = new InMemoryMockOrders(clock, Duration.ofSeconds(5));
        engine.seed(new Balance(account, 300, 0, Map.of()));
        OrderGateway gateway = spy(engine);
        var service = new VirtualOrderService(access, clock, clock, journal, gateway, engine);
        var id = service.draft(terms).draft().id();
        assertEquals(id, service.draft(terms).draft().id());
        assertThrows(IllegalStateException.class, () -> service.draft(
                new OrderDraft.Terms(terms.clientOrderId(), "005930", Side.SELL, 100, 3)));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; i++) tasks.add(pool.submit(() -> {
                start.await();
                return service.submit(id, terms, true);
            }));
            start.countDown();
            for (var t : tasks) t.get(10, TimeUnit.SECONDS);
        }
        verify(gateway).submit(any());
        assertEquals(300, engine.balance(account).reservedCash());
        var db = new JdbcTemplate(isolated);
        assertEquals(3, db.queryForObject(
                "SELECT count(*) FROM virtual_order_events WHERE reason_code='DUPLICATE_CLAIM'", Integer.class));
        assertEquals(1, db.queryForObject(
                "SELECT count(*) FROM virtual_order_events WHERE reason_code='KEY_CONFLICT'", Integer.class));
        assertEquals(State.OPEN, new JdbcOrderJournal(isolated).get(id).state());
        assertEquals(State.CANCELED, service.cancel(id).state());
        assertEquals(300, engine.balance(account).availableCash());
    }

    @Test void freezesPreviewAndAuditsOnlyCodesAcrossRetriesAndRejection() {
        var access = mock(VirtualOrderService.Access.class);
        when(access.requireOwner()).thenReturn(new VirtualOrderService.Owner(1, account));
        var clock = Clock.fixed(OPEN, KST);
        var gateway = mock(OrderGateway.class);
        var balances = mock(com.stock.api.order.port.VirtualBalanceReader.class);
        when(balances.balance(account)).thenReturn(new Balance(account, 600, 0, Map.of()),
                new Balance(account, 100, 0, Map.of()),
                new Balance(account, 900, 0, Map.of()));
        var service = new VirtualOrderService(access, clock, clock, journal, gateway, balances);
        var draft = service.draft(terms).draft();
        var id = draft.id();
        assertEquals(new BigDecimal("50.00"), draft.projectedWeightPercent());
        assertEquals(draft, service.draft(terms).draft());
        assertThrows(IllegalStateException.class, () -> service.submit(id, terms, false));
        assertThrows(IllegalStateException.class, () -> service.submit(id, terms, true));
        doThrow(new IllegalStateException("private details")).doNothing().when(access).requireTradable(any(), any());
        assertThrows(IllegalStateException.class, () -> service.submit(id, terms, true));
        assertEquals(State.DRAFT, journal.get(id).state());
        verifyNoInteractions(gateway);
        when(gateway.submit(draft.order())).thenReturn(new Receipt(draft.order(), OPEN, State.REJECTED,
                List.of(), Optional.of(Rejection.MARKET_CLOSED)));
        assertEquals(State.REJECTED, service.submit(id, terms, true).state());
        assertEquals(1, service.events(id).size());
        assertEquals(Rejection.MARKET_CLOSED, service.events(id).getFirst().rejection());
        assertEquals(draft, new JdbcOrderJournal(isolated).get(id).draft());
        assertEquals(List.of("CHECK_FAILED:CONFIRMATION", "CHECK_FAILED:INSUFFICIENT_CASH",
                "CHECK_FAILED:TRADABILITY", "REJECTED:MARKET_CLOSED"), new JdbcTemplate(isolated).queryForList(
                "SELECT event_type || ':' || reason_code FROM virtual_order_events WHERE reason_code IS NOT NULL ORDER BY id",
                String.class));
    }

    @Test void repeatedDraftSurvivesUnavailableBalanceAndStillChecksOwnerAndTerms() {
        var access = mock(VirtualOrderService.Access.class);
        when(access.requireOwner()).thenReturn(new VirtualOrderService.Owner(1, account));
        var clock = Clock.fixed(OPEN, KST);
        var gateway = mock(OrderGateway.class);
        var balances = mock(com.stock.api.order.port.VirtualBalanceReader.class);
        when(balances.balance(account)).thenReturn(new Balance(account, 300, 0, Map.of()))
                .thenThrow(new IllegalStateException("offline"));
        var service = new VirtualOrderService(access, clock, clock, journal, gateway, balances);
        var first = service.draft(terms);
        assertEquals(first, service.draft(terms));
        assertThrows(IllegalStateException.class, () -> service.draft(
                new OrderDraft.Terms(terms.clientOrderId(), "005930", Side.BUY, 100, 1)));
        when(access.requireOwner()).thenReturn(new VirtualOrderService.Owner(2, account));
        assertThrows(SecurityException.class, () -> service.draft(terms));
        verify(balances).balance(account);
        verifyNoInteractions(gateway);
        assertEquals(List.of("DRAFT", "CHECK_FAILED"), new JdbcTemplate(isolated).queryForList(
                "SELECT event_type FROM virtual_order_events ORDER BY id", String.class));
    }

    @Test void recordsSellCapacityAndExpiryButNeverAuditsAnotherOwnersRequest() {
        var access = mock(VirtualOrderService.Access.class);
        var owner = new VirtualOrderService.Owner(1, account);
        when(access.requireOwner()).thenReturn(owner);
        var clock = Clock.fixed(OPEN, KST);
        var gateway = mock(OrderGateway.class);
        var sell = new OrderDraft.Terms(terms.clientOrderId(), "005930", Side.SELL, 100, 3);
        var service = new VirtualOrderService(access, clock, clock, journal, gateway,
                a -> new Balance(a, 0, 0, Map.of()));
        var draft = service.draft(sell).draft();
        var id = draft.id();
        assertNull(draft.projectedWeightPercent());
        assertThrows(IllegalStateException.class, () -> service.submit(id, sell, true));
        var expired = new VirtualOrderService(access, Clock.fixed(draft.expiresAt(), KST), clock, journal,
                gateway, a -> { throw new AssertionError("unexpected balance read"); });
        assertThrows(IllegalStateException.class, () -> expired.submit(id, sell, true));
        when(access.requireOwner()).thenReturn(new VirtualOrderService.Owner(2, account));
        assertThrows(SecurityException.class, () -> service.submit(id, null, true));
        assertEquals(List.of("INSUFFICIENT_QUANTITY", "EXPIRED"), new JdbcTemplate(isolated).queryForList(
                "SELECT reason_code FROM virtual_order_events WHERE event_type='CHECK_FAILED' ORDER BY id", String.class));
        assertEquals(State.DRAFT, journal.get(id).state());
        verifyNoInteractions(gateway);
    }

    @Test void persistsUnknownAndAppliesCumulativeExecutionOnlyOnceAfterRestart() {
        var draft = OrderDraft.create(1, account, terms, DAY, OPEN);
        var id = draft.id();
        journal.create(draft);
        assertFalse(journal.claim(id, OPEN.plusSeconds(300)));
        assertTrue(journal.claim(id, OPEN));
        journal.unknown(id);
        var restarted = new JdbcOrderJournal(isolated);
        assertEquals(State.UNKNOWN, restarted.get(id).state());
        assertFalse(restarted.claim(id, OPEN));
        var fill = new Execution("f1", new Fill(99, 1, OPEN.plusSeconds(1).plusNanos(13)));
        var partial = new Receipt(draft.order(), OPEN.plusNanos(1), State.PARTIALLY_FILLED,
                List.of(fill), Optional.empty());
        restarted.record(id, partial);
        assertTrue(restarted.beginCancel(id).isPresent());
        assertTrue(restarted.beginCancel(id).isEmpty());
        assertTrue(restarted.record(id, partial).cancelPending());
        var done = new Receipt(draft.order(), partial.receivedAt(), State.CANCELED, List.of(fill), Optional.empty());
        assertFalse(restarted.record(id, done).cancelPending());
        assertEquals(done, restarted.record(id, partial).receipt());
        var db = new JdbcTemplate(isolated);
        assertEquals(1, db.queryForObject("SELECT count(*) FROM virtual_executions", Integer.class));
        assertEquals(6, db.queryForObject("SELECT count(*) FROM virtual_order_events", Integer.class));
    }

    @Test void timeoutBeforeDispatchNeedsSuccessfulLookupThenExplicitRetry() {
        var access = mock(VirtualOrderService.Access.class);
        when(access.requireOwner()).thenReturn(new VirtualOrderService.Owner(1, account));
        var clock = Clock.fixed(OPEN, KST);
        var engine = new InMemoryMockOrders(clock, Duration.ofSeconds(5));
        engine.seed(new Balance(account, 300, 0, Map.of()));
        var service = new VirtualOrderService(access, clock, clock, journal, engine, engine);
        var id = service.draft(terms).draft().id();
        service.submit(id, terms, true);
        var key = journal.get(id).draft().order().key();
        var gateway = spy(engine);
        doThrow(new OutcomeUnknown(new java.io.IOException())).doCallRealMethod().when(gateway).cancel(key);
        var recovering = new VirtualOrderService(access, clock, clock, new JdbcOrderJournal(isolated), gateway, gateway);
        assertTrue(recovering.cancel(id).cancelPending());
        doReturn(Optional.empty()).doCallRealMethod().when(gateway).find(key);
        assertTrue(recovering.find(id).cancelPending());
        assertFalse(recovering.find(id).cancelPending());
        verify(gateway).cancel(key);
        assertEquals(300, gateway.balance(account).reservedCash());
        assertEquals(State.CANCELED, recovering.cancel(id).state());
        assertEquals(300, gateway.balance(account).availableCash());
        verify(gateway, times(2)).cancel(key);
    }

    @Test void interruptedCancellationRecoversPartialWithoutReleasingANewerClaim() {
        var draft = OrderDraft.create(1, account, terms, DAY, OPEN);
        var id = draft.id();
        journal.create(draft);
        assertTrue(journal.claim(id, OPEN));
        var open = new Receipt(draft.order(), OPEN, State.OPEN, List.of(), Optional.empty());
        journal.record(id, open);
        var first = journal.beginCancel(id).orElseThrow();
        var restarted = new JdbcOrderJournal(isolated);
        assertTrue(restarted.recoverableCancel(id).isEmpty());
        assertTrue(restarted.record(id, open).cancelPending());
        new JdbcTemplate(isolated).update("""
                UPDATE virtual_order_events SET recorded_at=clock_timestamp()-interval '10 seconds' WHERE id=?
                """, first);
        var attempt = restarted.recoverableCancel(id);
        assertEquals(Optional.of(first), attempt);
        var fill = new Execution("f1", new Fill(99, 1, OPEN.plusSeconds(1)));
        var partial = new Receipt(draft.order(), OPEN, State.PARTIALLY_FILLED, List.of(fill), Optional.empty());
        assertFalse(restarted.record(id, partial, attempt).cancelPending());
        var second = restarted.beginCancel(id).orElseThrow();
        restarted.cancelUnknown(id, first);
        assertTrue(restarted.recoverableCancel(id).isEmpty());
        restarted.cancelUnknown(id, second);
        assertTrue(restarted.record(id, partial, attempt).cancelPending());
        var latest = restarted.recoverableCancel(id);
        assertTrue(restarted.record(id, open, latest).cancelPending());
        var canceled = new Receipt(draft.order(), OPEN, State.CANCELED, List.of(fill), Optional.empty());
        assertFalse(restarted.record(id, canceled, latest).cancelPending());
        assertTrue(restarted.beginCancel(id).isEmpty());
        assertEquals(1, new JdbcTemplate(isolated).queryForObject("SELECT count(*) FROM virtual_executions", Integer.class));
    }
}
