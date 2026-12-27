package com.stock.api.auth;

import com.stock.api.kis.*;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.guard.JdbcLiveOrderJournal;
import com.stock.api.order.guard.LiveOrderGuard.*;
import com.stock.api.order.guard.LiveOrderSender;
import com.stock.api.order.persistence.JdbcLiveInbox;
import com.stock.api.order.port.OrderGateway.*;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("local")
@Import(MockKisConfig.class)
class KisOrderFlowTest {
    @Autowired BrokerAccountService accounts;
    @Autowired SocialUserService users;
    @Autowired KisAccountResolver resolver;
    @Autowired KisAuthenticatedClient reads;
    @Autowired KisVault vault;
    @Autowired KisTokenProvider tokens;
    @Autowired MockKisConfig.Stub kis;
    @Autowired JdbcLiveOrderJournal journal;
    @Autowired JdbcLiveInbox inbox;
    @Autowired DataSource database;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;

    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    private static final Instant NOW = Instant.parse("2026-12-24T01:00:00Z");
    private long owner;
    private BrokerAccount account;
    private LimitOrder order;
    private Mode mode = Mode.LIVE;
    private boolean locked;
    private int sent, released;
    private KisLiveOrders service;
    private KisLiveOrders.Policy policy;
    private final List<Object> alerts = new ArrayList<>();

    @BeforeEach void setup() {
        owner = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        kis.reset();
        kis.reply(MockKisConfig.TOKEN);
        kis.reply(MockKisConfig.EMPTY);
        account = new BrokerAccount(accounts.connect(owner, new KisCredentials("REAL",
                "fixture-key","fixture-secret","00123456","01","demo-user")).accountId());
        kis.reset();
        order = new LimitOrder(new Key(account, UUID.randomUUID()), "0001A0", DAY, Side.BUY, 70000, 10);
        journal.setBuyLimits(owner, DAY, 1000000, 2000000, 3, false);
        policy = new KisLiveOrders.Policy() {
            public Mode mode() { return mode; }
            public long currentUserId() { return owner; }
            public boolean tradingLocked(long user, BrokerAccount broker) { return locked; }
            public Market market(long user, BrokerAccount broker, MarketKey key, long price) {
                return new Market(key,true,MarketPhase.REGULAR,NOW.plusSeconds(300),true,NOW,
                        70000,true,50000,90000,100,100);
            }
        };
        service = new KisLiveOrders(policy, resolver, journal, InstantSource.fixed(NOW),
                Duration.ofSeconds(3), reads, user -> broker -> {
            assertEquals(owner, user);
            assertEquals(account, broker);
            return new LiveOrderSender.Channel(broker, this, submitted -> {
                sent++;
                return new LiveOrderSender.Accepted(submitted, "00012", "0000000007");
            }, () -> {}, () -> released++);
        });
    }

    @AfterEach void cleanup() {
        for (String table : List.of("live_order_alerts", "live_execution_notices", "live_executions", "live_order_events"))
            db.update("DELETE FROM " + table + " WHERE order_id IN (SELECT id FROM live_orders WHERE user_id=?)", owner);
        db.update("DELETE FROM live_orders WHERE user_id=?", owner);
        db.update("DELETE FROM live_buy_limits WHERE user_id=?", owner);
        for (var entry : accounts.list(owner)) accounts.disconnect(owner, entry.accountId());
        db.update("DELETE FROM broker_accounts WHERE user_id=?", owner);
        db.update("DELETE FROM users WHERE id=?", owner);
    }

    private void capacity(int market, int limit) {
        for (int qty : new int[]{market,limit})
            kis.reply("""
                    {"rt_cd":"0","output":{"nrcvb_buy_amt":"900000","nrcvb_buy_qty":"%d"}}
                    """.formatted(qty));
    }

    private void sellingPower() {
        kis.reply("""
                {"rt_cd":"0","output":{"pdno":"0001A0","ord_psbl_qty":"10"}}
                """);
    }

    private String page(String branch, int filled) {
        return """
                {"rt_cd":"0","ctx_area_fk100":"fk ","ctx_area_nk100":"nk+2","output1":[
                {"ord_dt":"20261224","ord_gno_brno":"%s","odno":"0000000007","orgn_odno":"0000000000",
                 "pdno":"0001A0","sll_buy_dvsn_cd":"02","ord_qty":"10","tot_ccld_qty":"%d",
                 "rmn_qty":"%d","rjct_qty":"0","cnc_cfrm_qty":"0","cncl_yn":"N"}]}
                """.formatted(branch, filled, 10-filled);
    }

    private KisExecutionSession session(long user) {
        return new KisExecutionSession(user, new Scope(account, DAY), resolver, vault, reads,
                json, alerts::add, database);
    }

    private String notice() {
        String[] fields = new String[26];
        Arrays.fill(fields,"");
        fields[1]="0012345601"; fields[2]="0000000007"; fields[4]="02"; fields[8]="0001A0";
        fields[9]="3"; fields[10]="69900"; fields[11]="100001"; fields[12]="0"; fields[13]="2";
        fields[15]="00012"; fields[16]="10";
        return String.join("^", fields);
    }

    @Test void earlyNoticeWaitsForExactBranchAndNumberBeforePersistence() throws Exception {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft,NOW));
        try (var session = session(owner)) {
            assertEquals(1, session.onNotice(notice()).missing().size());
            assertEquals(1, session.onNotice(notice()).missing().size());
            assertTrue(kis.requests.isEmpty());
            assertTrue(inbox.list(owner,account).isEmpty());
            assertEquals(State.SUBMITTING, journal.find(owner,draft.id()).orElseThrow().state());
            journal.record(new LiveOrderSender.Accepted(order, "00012", "0000000007"));
            kis.reply(200,page("00012",3),"D");
            var report = session.refresh();
            assertTrue(report.missing().isEmpty());
            assertEquals(com.stock.api.order.execution.ExecutionReconciler.Coverage.MATCHED,
                    report.results().values().iterator().next().coverage());
            assertEquals(1, alerts.size());
            assertEquals(1, db.queryForObject("SELECT count(*) FROM live_execution_notices WHERE order_id=?",
                    Integer.class,draft.id()));
        }
    }

    @Test void guardedSubmissionAndAccountBoundNoticeReconcileAcrossPagesAndReconnect() throws Exception {
        var draft = service.draft(order);
        assertEquals(draft, service.draft(order));
        assertThrows(IllegalStateException.class, () -> service.submit(draft.id(), order, false));
        locked = true;
        assertThrows(SecurityException.class, () -> service.submit(draft.id(), order, true));
        locked = false;
        assertTrue(kis.requests.isEmpty());
        capacity(11,10);
        service.submit(draft.id(),order,true);
        assertEquals(2,kis.requests.size());
        assertEquals(1,released);
        assertThrows(IllegalStateException.class, () -> service.submit(draft.id(),order,true));
        assertEquals(1,sent);
        assertEquals(State.OPEN, journal.find(owner,draft.id()).orElseThrow().state());
        assertThrows(ResponseStatusException.class, () -> session(owner + 100000));
        var notice = notice();
        try (var session = session(owner)) {
            assertThrows(IllegalArgumentException.class,
                    () -> session.onNotice(notice.replace("0012345601","0012345602")));
            kis.reply(200,page("00099",10),"F");
            kis.reply(200,page("00012",3),"E");
            session.onNotice(notice);
            assertTrue(kis.requests.getLast().contains("CTX_AREA_FK100=fk%20&CTX_AREA_NK100=nk%2B2"));
            assertEquals(State.PARTIALLY_FILLED, journal.find(owner,draft.id()).orElseThrow().state());
            kis.reply(200,page("00012",3),"D");
            session.onNotice(notice);
            assertEquals(1, alerts.size());
            assertEquals(1, db.queryForObject("SELECT count(*) FROM live_execution_notices WHERE order_id=?",
                    Integer.class,draft.id()));
        }
        try (var session = session(owner)) {
            kis.reply(200,page("00012",10),"D");
            session.refresh();
            assertEquals(State.FILLED, journal.find(owner,draft.id()).orElseThrow().state());
            assertEquals(List.of(10L,3L),inbox.list(owner,account).stream().map(JdbcLiveInbox.Notice::cumulative).toList());
            accounts.disconnect(owner,account.id());
            assertThrows(ResponseStatusException.class, session::refresh);
        }
    }

    @Test void neitherMarketNorLimitReferenceCanExpandTheOtherCeiling() {
        var draft = service.draft(order);
        capacity(9,12);
        assertThrows(IllegalStateException.class, () -> service.submit(draft.id(),order,true));
        assertEquals(0,sent);
        assertEquals(1,released);
        capacity(12,9);
        sellingPower();
        var key = new MarketKey(order.symbol(),MarketKey.Venue.KRX,DAY);
        assertEquals(9,new KisOrderCapacity(reads,InstantSource.fixed(NOW))
                .requireOwnedCapacity(owner,account.id(),key,70000).maxBuyQuantity());
    }

    @Test void mockHttpSubmissionMapsBrokerReferenceAndLeavesNoRetryPathOnAmbiguousResponse() {
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        try (var channels = kis.channels(resolver, vault, tokens, json, clock)) {
            var live = new KisLiveOrders(policy, resolver, journal, clock, Duration.ofSeconds(3), reads,
                    channels::forUser);
            var draft = live.draft(order);
            capacity(11, 10);
            kis.reply("""
                    {"rt_cd":"0","msg_cd":"OK","output":{"KRX_FWDG_ORD_ORGNO":"00012","ODNO":"0000000007"}}
                    """);
            var decision = live.submit(draft.id(), order, true);
            assertInstanceOf(LiveOrderSender.Accepted.class, decision);
            var saved = journal.find(owner, draft.id()).orElseThrow();
            assertEquals("00012", saved.brokerBranch());
            assertEquals("0000000007", saved.brokerOrderNo());
            assertEquals(State.OPEN, saved.state());

            var sell = new LimitOrder(new Key(account, UUID.randomUUID()), order.symbol(),DAY,Side.SELL,70000,1);
            var change = live.draft(sell);
            sellingPower();
            kis.reply(503, "{}", "");
            assertThrows(OutcomeUnknown.class, () -> live.submit(change.id(), sell, true));
            assertEquals(State.UNKNOWN, journal.find(owner,change.id()).orElseThrow().state());
            assertThrows(IllegalStateException.class, () -> live.submit(change.id(), sell, true));
            assertEquals(2, kis.requests.stream().filter(s -> s.startsWith("POST ")).count());
            assertTrue(kis.requests.getLast().contains("TTTC0011U"));
        }
    }

    @Test void nonLiveModesNeverCreateOrDispatchBrokerOrders() {
        for (var m : List.of(Mode.DISABLED,Mode.VIRTUAL,Mode.REPLAY)) {
            mode=m;
            assertThrows(IllegalStateException.class, () -> service.draft(order));
        }
        assertTrue(kis.requests.isEmpty());
        assertTrue(journal.find(owner,order.key()).isEmpty());
        assertEquals(0,sent);
    }
}
