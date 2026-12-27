package com.stock.api.order.persistence;

import com.stock.api.order.application.OrderDraft;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.mock.InMemoryMockOrders;
import com.stock.api.order.port.OrderGateway;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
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
        assertEquals(State.OPEN, new JdbcOrderJournal(isolated).get(id).state());
        assertEquals(State.CANCELED, service.cancel(id).state());
        assertEquals(300, engine.balance(account).availableCash());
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
        assertTrue(restarted.beginCancel(id));
        assertFalse(restarted.beginCancel(id));
        assertTrue(restarted.record(id, partial).cancelPending());
        var done = new Receipt(draft.order(), partial.receivedAt(), State.CANCELED, List.of(fill), Optional.empty());
        assertFalse(restarted.record(id, done).cancelPending());
        assertEquals(done, restarted.record(id, partial).receipt());
        var db = new JdbcTemplate(isolated);
        assertEquals(1, db.queryForObject("SELECT count(*) FROM virtual_executions", Integer.class));
        assertEquals(6, db.queryForObject("SELECT count(*) FROM virtual_order_events", Integer.class));
    }
}
