package com.stock.api.order.execution;

import com.stock.api.order.guard.JdbcLiveOrderJournal;
import com.stock.api.order.guard.LiveOrderGuard.Draft;
import com.stock.api.order.guard.LiveOrderSender;
import com.stock.api.order.persistence.JdbcLiveInbox;
import com.stock.api.order.port.OrderGateway.Key;
import com.stock.api.order.port.OrderGateway.LimitOrder;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.Side;
import com.stock.api.order.port.OrderGateway.State;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.*;

import static com.stock.api.order.execution.ExecutionRecovery.*;
import static com.stock.api.order.execution.KisExecutions.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none",
        "spring.datasource.hikari.maximum-pool-size=3", "spring.datasource.hikari.schema=public"})
class JdbcExecutionLedgerTest {
    private static final Scope DAY = new Scope(new BrokerAccount(5), LocalDate.of(2026, 6, 1));
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Order FIRST = order(1);
    private static final Order SECOND = order(2);
    private final String schema = "execution_test_" + UUID.randomUUID().toString().replace("-", "");
    private final List<Alert> alerts = new CopyOnWriteArrayList<>();
    private final ApplicationEventPublisher collect = event -> alerts.add((Alert) event);
    @Autowired DataSource database;
    private DataSource isolated;
    private JdbcTemplate db;

    @Test void optionalTotalsDoNotTurnARepeatedFillIntoANewExecution() {
        var without = new Snapshot(FIRST, 3, 7, 0, 0, "KRX");
        var with = new Snapshot(FIRST, 3, 7, 0, 0, "KRX", 207000L);
        var old = new ExecutionReconciler(FIRST);
        old.accept(without);
        assertEquals(ExecutionReconciler.Change.DUPLICATE, old.accept(with).change());
        var current = new ExecutionReconciler(FIRST);
        current.accept(with);
        assertEquals(ExecutionReconciler.Change.DUPLICATE, current.accept(without).change());
        assertEquals(ExecutionReconciler.Change.CONFLICT,
                current.accept(new Snapshot(FIRST, 3, 7, 0, 0, "KRX", 208000L)).change());
        assertEquals(with, current.history().confirmed());
    }

    @BeforeEach void setup() {
        new JdbcTemplate(database).execute("CREATE SCHEMA " + schema);
        isolated = new DelegatingDataSource(database) {
            @Override public Connection getConnection() throws SQLException {
                var connection = super.getConnection();
                connection.setSchema(schema);
                return connection;
            }
        };
        db = new JdbcTemplate(isolated);
        var orders = new ClassPathResource("db/migration/V5__live_orders.sql");
        new ResourceDatabasePopulator(orders,
                new ClassPathResource("db/migration/V6__live_executions.sql"),
                new ClassPathResource("db/migration/V10__live_order_actions.sql"),
                new ClassPathResource("db/migration/V11__live_order_preview.sql"),
                new ClassPathResource("db/migration/V15__live_change_baseline.sql"),
                new ClassPathResource("db/migration/V16__pending_execution_notices.sql"),
                new ClassPathResource("db/migration/V17__live_order_venue.sql"),
                new ClassPathResource("db/migration/V20__execution_fill_amount.sql"),
                new ClassPathResource("db/migration/V29__preserve_daily_buy_budget.sql")).execute(isolated);
        seed(DAY, FIRST);
    }

    @AfterEach void cleanup() {
        new JdbcTemplate(database).execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    private static Order order(int number) {
        return new Order(new Id(DAY, "00123", "%010d".formatted(number)), Optional.empty(), "005930", Side.BUY, 10);
    }

    private void seed(Scope scope, Order order) {
        db.update("""
                INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,quantity,
                    limit_price,state,broker_branch,broker_order_no)
                VALUES (?,1,?,?,?,?,'BUY',10,70000,'OPEN',?,?)
                """, UUID.randomUUID(), scope.account().id(), UUID.randomUUID(), scope.day(), order.symbol(),
                order.id().branch(), order.id().number());
    }

    private static String row(Order order, int filled, int canceled, int rejected) {
        return """
                {"ord_dt":"20260601","ord_gno_brno":"00123","odno":"%s","orgn_odno":"0000000000",
                "pdno":"005930","sll_buy_dvsn_cd":"02","ord_qty":"10","tot_ccld_qty":"%d",
                "rmn_qty":"%d","cnc_cfrm_qty":"%d","rjct_qty":"%d","cncl_yn":"%s"}
                """.formatted(order.id().number(), filled, 10 - filled - canceled - rejected,
                canceled, rejected, canceled == 0 ? "N" : "Y");
    }

    private ExecutionRecovery open(ApplicationEventPublisher events, String... rows) {
        return ExecutionRecovery.jdbc(DAY, JSON, (scope, cursor) -> new Page(scope, "D",
                "{\"rt_cd\":\"0\",\"output1\":[" + String.join(",", rows) + "]}"), events, isolated);
    }

    private int count(String table) {
        return db.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    @Test void marketEstimateDoesNotConstrainFillsAndRevisionsRequireTheCorrectParent() {
        db.update("UPDATE live_orders SET limit_price=NULL,action_kind='MARKET',market_risk_price=70000");
        var notice = new Notice(FIRST, "00", Event.FILL, LocalTime.of(9, 15), 3, 71000);
        open(collect, row(FIRST, 3, 0, 0)).onNotice(notice);
        seed(DAY, SECOND);
        db.update("""
                UPDATE live_orders SET action_kind='REVISE',
                    original_id=(SELECT id FROM live_orders WHERE broker_order_no=?) WHERE broker_order_no=?
                """, FIRST.id().number(), SECOND.id().number());
        var first = row(FIRST, 3, 0, 0);
        var second = row(SECOND, 2, 0, 0);
        assertThrows(IllegalStateException.class, () -> open(collect, first, second).refresh());
        open(collect, first, second.replace("0000000000", FIRST.id().number())).refresh();
        assertEquals(List.of(3L, 2L), alerts.stream().map(a -> a.key().cumulative()).toList());
    }

    @Test void changeConfirmationAloneCannotProveAParentReduction() {
        seed(DAY, SECOND);
        db.update("""
                UPDATE live_orders SET action_kind='CANCEL', limit_price=NULL, parent_canceled_before=0,
                    original_id=(SELECT id FROM live_orders WHERE broker_order_no=?) WHERE broker_order_no=?
                """, FIRST.id().number(), SECOND.id().number());
        var child = new Order(SECOND.id(), Optional.of(FIRST.id().number()), FIRST.symbol(), Side.BUY, 10);
        var notice = new Notice(child, "2", Event.CONFIRMED, LocalTime.NOON, 0, 0);
        var cancel = row(SECOND, 0, 10, 0).replace("0000000000", FIRST.id().number());
        var notYet = open(collect, cancel, row(FIRST, 0, 0, 0)).onNotice(notice);
        assertFalse(notYet.complete());
        assertTrue(notYet.diagnostic().contains("UNRESOLVED"));
        assertFalse(open(collect, cancel).refresh().complete());
        db.update("UPDATE live_orders SET parent_canceled_before=NULL WHERE action_kind='CANCEL'");
        assertFalse(open(collect, cancel, row(FIRST, 0, 10, 0)).refresh().complete());
        assertTrue(alerts.isEmpty());
    }

    @Test void partialFillThenCancelIsCumulativeAndNeverInventsPrices() {
        seed(new Scope(new BrokerAccount(6), DAY.day()), FIRST);
        seed(new Scope(DAY.account(), DAY.day().minusDays(1)), FIRST);
        open(collect, row(FIRST, 3, 0, 0)).refresh();
        open(collect, row(FIRST, 3, 2, 0)).refresh();
        open(collect, row(FIRST, 4, 6, 0)).refresh();
        var stale = open(collect, row(FIRST, 3, 2, 0)).refresh();
        assertEquals(ExecutionReconciler.Change.STALE, stale.results().get(FIRST.id()).change());
        assertEquals(List.of(3L, 4L), alerts.stream().map(a -> a.key().cumulative()).toList());
        assertEquals(State.CANCELED, alerts.getLast().state());
        assertEquals(0, alerts.getLast().remaining());
        assertEquals(2, count("live_orders WHERE state='OPEN'"));
        assertEquals(1, count("live_orders WHERE state='CANCELED'"));
        assertEquals(3, count("live_executions"));
        assertEquals(1, count("live_executions WHERE filled=4 AND canceled=6 AND remaining=0"));
        assertEquals(0, count("live_execution_notices"));
    }

    @Test void scopeAndIdentityMismatchOrMissingPageCannotPartiallyCommit() {
        seed(DAY, SECOND);
        var valid = row(FIRST, 10, 0, 0);
        var missing = open(collect, valid).refresh();
        assertEquals(Set.of(SECOND.id()), missing.missing());
        var other = row(SECOND, 1, 0, 0);
        for (var bad : List.of(other.replace("005930","000660"), other.replace("\"02\"","\"01\""),
                other.replace("0000000000", FIRST.id().number()))) {
            assertThrows(IllegalStateException.class, () -> open(collect, valid, bad).refresh());
        }
        assertThrows(IllegalArgumentException.class,
                () -> open(collect, valid, other.replace("20260601", "20260531")).refresh());
        var wrong = new Scope(new BrokerAccount(8), DAY.day());
        var foreign = new Order(new Id(wrong, "00123", FIRST.id().number()), Optional.empty(), "005930", Side.BUY, 10);
        assertThrows(IllegalArgumentException.class, () -> open(collect).track(foreign));
        assertThrows(IllegalArgumentException.class, () -> open(collect).track(order(3)));
        var aborted = ExecutionRecovery.jdbc(DAY, JSON, (scope, cursor) -> new Page(scope, "F",
                "{\"rt_cd\":\"0\",\"output1\":[" + valid + "," + other + "]}"), collect, isolated);
        assertThrows(IllegalStateException.class, aborted::refresh);
        assertEquals(0, count("live_executions"));
        assertEquals(2, count("live_orders WHERE state='OPEN'"));
        assertTrue(alerts.isEmpty());
    }

    @Test void noticesSurviveLookupFailureButAreNotIndependentConfirmedExecutions() {
        var failed = ExecutionRecovery.jdbc(DAY, JSON, (s, c) -> null, collect, isolated);
        var notice = new Notice(FIRST, "00", Event.FILL, LocalTime.of(9, 15, 2), 3, 69000);
        failed.track(FIRST);
        assertThrows(IllegalStateException.class, () -> failed.onNotice(notice));
        assertThrows(IllegalArgumentException.class, () -> failed.onNotice(
                new Notice(FIRST, "00", Event.FILL, notice.time(), 3, 71000)));
        assertEquals(0, count("live_executions"));
        var conflict = open(collect, row(FIRST, 0, 10, 0)).refresh();
        assertEquals(ExecutionReconciler.Change.CONFLICT, conflict.results().get(FIRST.id()).change());
        var good = open(collect, row(FIRST, 3, 0, 0)).onNotice(notice);
        assertEquals(ExecutionReconciler.Coverage.MATCHED, good.results().get(FIRST.id()).coverage());
        assertEquals(1, count("live_execution_notices WHERE price=69000"));
        assertEquals(1, alerts.size());
    }

    @Test void failedOrderRetainsAlertOrderAcrossRestartWithoutBlockingARejection() {
        seed(DAY, SECOND);
        ApplicationEventPublisher failing = event -> {
            if (((Alert) event).key().order().equals(FIRST.id())) throw new IllegalStateException();
            collect.publishEvent(event);
        };
        for (int n : List.of(3, 10)) {
            var worker = open(failing, row(FIRST, n, 0, 0), row(SECOND, 0, 0, 10));
            assertThrows(IllegalStateException.class, worker::refresh);
        }
        assertEquals(1, count("live_orders WHERE state='REJECTED'"));
        assertEquals(1, count("live_orders WHERE state='FILLED'"));
        assertEquals(2, count("live_executions WHERE delivered_at IS NULL"));
        assertEquals(Kind.REJECTION, alerts.getFirst().key().kind());
        open(collect).retryPending();
        open(collect).retryPending();
        assertEquals(List.of(10L, 3L, 10L), alerts.stream().map(a -> a.key().cumulative()).toList());
        assertEquals(3, count("live_executions WHERE delivered_at IS NOT NULL"));
    }

    @Test void interruptedDeliveryReplaysSameKeyEvenDuringLookupOutage() {
        var worker = open(event -> {
            collect.publishEvent(event);
            throw new AssertionError("interrupt before acknowledgement");
        }, row(FIRST, 10, 0, 0));
        assertThrows(AssertionError.class, worker::refresh);
        var outage = ExecutionRecovery.jdbc(DAY, JSON, (s, c) -> null, collect, isolated);
        assertThrows(IllegalStateException.class, outage::refresh);
        outage.retryPending();
        assertEquals(2, alerts.size());
        assertEquals(alerts.getFirst(), alerts.getLast());
        assertEquals(1, count("live_executions"));
    }

    @Test void storageFailureOnSecondOrderRollsBackProgressAndDeliveryForBoth() {
        seed(DAY, SECOND);
        db.execute("ALTER TABLE live_executions ADD CONSTRAINT simulate_failure CHECK (filled <> 4)");
        var worker = open(collect, row(FIRST, 3, 0, 0), row(SECOND, 4, 0, 0));
        assertThrows(DataIntegrityViolationException.class, worker::refresh);
        assertEquals(0, count("live_executions"));
        assertEquals(2, count("live_orders WHERE state='OPEN'"));
        assertTrue(alerts.isEmpty());
        db.execute("ALTER TABLE live_executions DROP CONSTRAINT simulate_failure");
        worker.refresh();
        assertEquals(2, alerts.size());
    }

    @Test void concurrentWorkersConfirmAndDeliverOnce() throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var jobs = new ArrayList<Future<Report>>();
            for (int i = 0; i < 8; i++) jobs.add(pool.submit(() -> {
                start.await();
                return open(collect, row(FIRST, 10, 0, 0)).refresh();
            }));
            start.countDown();
            for (var job : jobs) assertEquals(State.FILLED,
                    job.get(10, TimeUnit.SECONDS).results().get(FIRST.id()).confirmed().orElseThrow().state());
        }
        assertEquals(1, alerts.size());
        assertEquals(1, count("live_executions"));
    }

    @Test void journalToInboxSurvivesRestartAndKeepsOwnershipAndReadTime() throws java.io.IOException {
        var account = new BrokerAccount(9);
        var scope = new Scope(account, DAY.day());
        var journal = new JdbcLiveOrderJournal(isolated);
        var now = java.time.Instant.parse("2026-06-01T00:15:00Z");
        journal.setBuyLimits(1, DAY.day(), 1_000_000, 2_000_000, 5, false);
        var order = new LimitOrder(new Key(account, UUID.randomUUID()), "0001A0", DAY.day(), Side.BUY, 70000, 10);
        var draft = journal.saveDraft(1, account, new Draft(UUID.randomUUID(), 1, order, now));
        assertTrue(journal.claim(draft, now));
        journal.record(new LiveOrderSender.Accepted(order, "00123", "0000000001"));
        var inbox = new JdbcLiveInbox(isolated);
        assertTrue(inbox.list(1, account).isEmpty());
        for (int filled : List.of(3, 3, 10)) {
            var raw = row(FIRST, filled, 0, 0).replace("005930", "0001A0");
            try (var worker = ExecutionRecovery.jdbc(scope, JSON, (day, cursor) -> new Page(day, "D",
                    "{\"rt_cd\":\"0\",\"output1\":[" + raw + "]}"), collect, isolated)) {
                worker.refresh();
            }
            var expected = filled == 3 ? State.PARTIALLY_FILLED : State.FILLED;
            assertEquals(expected, new JdbcLiveOrderJournal(isolated).find(1, draft.id()).orElseThrow().state());
        }
        var notices = inbox.list(1, account);
        assertEquals(List.of(10L, 3L), notices.stream().map(JdbcLiveInbox.Notice::cumulative).toList());
        var id = notices.getFirst().id();
        assertTrue(inbox.list(2, account).isEmpty());
        assertFalse(inbox.read(2, account, id));
        assertFalse(inbox.read(1, DAY.account(), id));
        assertTrue(inbox.read(1, account, id));
        var readAt = inbox.list(1, account).getFirst().readAt();
        assertNotNull(readAt);
        var reopened = new JdbcLiveInbox(isolated);
        assertTrue(reopened.read(1, account, id));
        assertEquals(readAt, reopened.list(1, account).getFirst().readAt());
        var next = new LimitOrder(new Key(account, UUID.randomUUID()), "005930", DAY.day(), Side.BUY, 70000, 1);
        assertTrue(journal.claim(journal.saveDraft(1, account, new Draft(UUID.randomUUID(), 1, next, now)), now));
        journal.record(new LiveOrderSender.Rejected(next, "DENIED"));
        journal.record(new LiveOrderSender.Rejected(next, "DENIED"));
        assertEquals(3, reopened.list(1, account).size());
        assertEquals(Kind.REJECTION, reopened.list(1, account).getFirst().kind());
    }
}
