package com.stock.api.auth;

import com.stock.api.market.stream.LiveMarketHealth;
import com.stock.api.market.kiwoom.LiveFeedFixture;
import org.springframework.transaction.support.TransactionTemplate;
import com.stock.api.common.config.ServiceTraffic;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import com.stock.api.kis.*;
import com.stock.api.kis.ratelimit.KisRestExecutor;
import com.stock.api.kis.ratelimit.KisRestTransport;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.quote.KisQuoteSource;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.execution.ExecutionRecovery;
import com.stock.api.order.guard.JdbcLiveOrderJournal;
import com.stock.api.order.guard.JdbcLiveActions;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.kis.KisOrderAdapter;
import com.stock.api.order.kis.KisOrderTransport.Reference;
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
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc
@SpringBootTest(properties={"orders.live.enabled=true","orders.live.recovery-initial-delay=3600000", "market.server.sharing-enabled=true",
        "market.server.app-key=market-key", "market.server.app-secret=market-secret", "market.krx.sessions[2026-12-24].open=09:00",
        "market.krx.sessions[2026-12-24].close=15:30"})
@ActiveProfiles("local")
@Import({MockKisConfig.class,KisOrderFlowTest.Wiring.class})
class KisOrderFlowTest {
    @TestConfiguration(proxyBeanMethods=false)
    static class Wiring {
        @Bean @Primary
        KisOrderChannels testChannels(MockKisConfig.Stub kis, KisAccountResolver resolver, KisVault vault,
                                      KisTokenProvider tokens, ObjectMapper json) {
            return kis.channels(resolver, vault, tokens, json, Clock.fixed(NOW, ZoneOffset.UTC));
        }

        @Bean
        StreamLease testSubscriptions() { return new StreamLease(); }

        @Bean
        ExecutionFeedStatus testExecutions() {
            return org.mockito.Mockito.mock(ExecutionFeedStatus.class);
        }

        @Bean
        LiveMarketHealth testFeed() {
            return new LiveMarketHealth() {
                public boolean eligible(long user, MarketKey key) {
                    return key.equals(new MarketKey("0001A0",MarketKey.Venue.KRX,DAY));
                }
                public ManualStatus manualLimit(long user, MarketKey key) {
                    return eligible(user, key) ? ManualStatus.READY : ManualStatus.WRONG_VIEW;
                }
                public Optional<com.stock.api.market.stream.MarketEvent.Book> selectedBook(AccountSession login, MarketKey key) {
                    return eligible(login.userId(), key)
                            ? Optional.of(LimitReferenceControllerTest.book(key, NOW, 70100, 70000)) : Optional.empty();
                }
            };
        }

        @Bean @Primary
        LiveOrderController.Server testServer(KisOrderChannels channels, JdbcTemplate db, ServiceTraffic traffic) {
            var clock = Clock.fixed(NOW,ZoneOffset.UTC);
            return new LiveOrderController.Server(new LiveTradingRules(db,clock), clock, Duration.ofSeconds(3), channels, traffic::accepting);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired LiveRecoveryController recoveryApi;
    @Autowired LiveExecutionRecovery recovery;
    @Autowired StreamLease lease;

    static class StreamLease implements ExecutionSubscriptions {
        volatile AccountMarketHandshake.Member member;
        volatile boolean released;
        @Override public Runnable subscribe(AccountMarketHandshake.Member member) {
            this.member=member;
            released=false;
            return () -> released=true;
        }
    }
    @Autowired LiveOrderController.Server wired;
    @Autowired KrxOrderMarket marketData;
    @Autowired BrokerAccountService accounts;
    @Autowired SocialUserService users;
    @Autowired KisAccountResolver resolver;
    @Autowired KisAuthenticatedClient reads;
    @Autowired KisVault vault;
    @Autowired KisTokenProvider tokens;
    @Autowired KisServerQuotes quotes;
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
    private Runnable onMarket = () -> {};
    private InstantSource marketClock = InstantSource.fixed(NOW);
    private int sent, released;
    private KisLiveOrders service;
    private KisLiveOrders.Policy policy;
    private final List<Object> alerts = new ArrayList<>();

    @BeforeEach void setup() {
        owner = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        MockKisConfig.prepareQuotes(quotes, kis);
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
            public java.util.function.Supplier<Market> prepareMarketPrice(long user, BrokerAccount broker, MarketKey key) {
                return () -> market(user, broker, key, 0);
            }
            public java.util.function.Supplier<KisLiveOrders.CancelWindow> prepareCancellation(
                    long user, BrokerAccount broker, MarketKey key) {
                var sampled = marketClock.instant();
                return () -> {
                    onMarket.run();
                    return new KisLiveOrders.CancelWindow(key, sampled, NOW.plusSeconds(300));
                };
            }
            public boolean tradingLocked(long user, BrokerAccount broker) { return locked; }
            public InstrumentLimits draftLimits(long user, BrokerAccount broker, MarketKey key, long price) {
                return new LiveOrderController.Limits(true,100,100);
            }
            public Market market(long user, BrokerAccount broker, MarketKey key, long price) {
                onMarket.run();
                return new Market(key,true,MarketPhase.REGULAR,NOW.plusSeconds(300),true,marketClock.instant(),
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

    private Long addedStock;

    private void allowInstrument() {
        db.update("INSERT INTO live_trading_permissions VALUES (?,?,?,false)",owner,account.id(),DAY);
        db.update("INSERT INTO live_symbol_limits VALUES (?,?,?,?,100)",owner,account.id(),DAY,order.symbol());
        addedStock = db.queryForList("""
                INSERT INTO stocks(market,symbol,isin,name,stock_type)
                VALUES ('KOSPI',?,'KR0000000000','test','COMMON') ON CONFLICT DO NOTHING RETURNING id
                """,Long.class,order.symbol()).stream().findFirst().orElse(null);
    }

    @AfterEach void cleanup() {
        db.update("DELETE FROM live_receipt_cancels WHERE user_id=?",owner);
        db.update("DELETE FROM live_trading_permissions WHERE user_id=?",owner);
        if (addedStock != null) db.update("DELETE FROM stocks WHERE id=?",addedStock);
        for (String table : List.of("live_order_alerts", "live_execution_notices", "live_executions", "live_order_events"))
            db.update("DELETE FROM " + table + " WHERE order_id IN (SELECT id FROM live_orders WHERE user_id=?)", owner);
        db.update("DELETE FROM live_orders WHERE user_id=?", owner);
        db.update("DELETE FROM live_buy_limits WHERE user_id=?", owner);
        for (var entry : accounts.list(owner)) accounts.disconnect(owner, entry.accountId());
        db.update("DELETE FROM broker_accounts WHERE user_id=?", owner);
        db.update("DELETE FROM users WHERE id=?", owner);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(Side.class)
    void kiwoomChartUsesSeparateKisOrderReadsAndKeepsReviewedPrice(
            Side side, @Autowired TransactionTemplate tx) throws Exception {
        var key = LiveFeedFixture.KEY;
        var clock = LiveFeedFixture.CLOCK;
        var day = key.tradingDay();
        journal.setBuyLimits(owner,day,100000,200000,3,false);
        db.update("INSERT INTO live_trading_permissions VALUES (?,?,?,false)",owner,account.id(),day);
        db.update("INSERT INTO live_symbol_limits VALUES (?,?,?,?,3)",owner,account.id(),day,key.symbol());
        addedStock = db.queryForList("""
                INSERT INTO stocks(market,symbol,isin,name,stock_type)
                VALUES ('KOSPI',?,'KR0000000000','test','COMMON') ON CONFLICT DO NOTHING RETURNING id
                """,Long.class,key.symbol()).stream().findFirst().orElse(null);
        var login = new AccountSession(owner,true);
        var request = new MockHttpServletRequest("POST","/");
        request.getSession().setAttribute(AccountSession.ATTRIBUTE,login);
        request.setAttribute(AccountSession.ATTRIBUTE,login);
        var member = new AccountMarketHandshake.Member(request.getSession(),login,null);
        try (var feed = new LiveFeedFixture(db,tx,json);
             var channels = kis.channels(resolver,vault,tokens,json,clock)) {
            feed.backfill();
            feed.tail(true,false,false,0,"3");
            var validation = new OrderQuoteFixture();
            var data = validation.market(feed,json);
            var server = new LiveOrderController.Server(new LiveTradingRules(db,clock,true),clock,
                    Duration.ofSeconds(3),channels);
            var controller = new LiveOrderController(server,data,resolver,journal,database,reads);
            var terms = new LiveOrderController.Terms(UUID.randomUUID(),day,LiveOrderController.Kind.LIMIT,
                    key.symbol(),side,1,16000L,null);
            try (var chart = feed.access().authorize(member).orElseThrow().openChart().apply(key)) {
                kis.reply(PORTFOLIO.replace("0001A0",key.symbol()));
                var review = controller.draft(request,account.id(),terms).data().review();
                assertEquals(16000L,review.terms().limitPrice());
                assertEquals(1,validation.priceCalls);
                assertEquals(1,kis.requests.size());
                kis.reset();
                if (side==Side.BUY) {
                    for (int unit : new int[]{19000,16000})
                        kis.reply("""
                                {"rt_cd":"0","output":{"nrcvb_buy_amt":"80000","ord_psbl_cash":"80000",
                                "nrcvb_buy_qty":"3","psbl_qty_calc_unpr":"%d"}}
                                """.formatted(unit));
                } else {
                    kis.reply("""
                            {"rt_cd":"0","output":{"pdno":"010140","ord_psbl_qty":"3"}}
                            """);
                }
                accepted(7);
                var confirmation = new LiveOrderController.Confirmation(review,true);
                assertEquals(State.OPEN,controller.submit(request,account.id(),review.id(),confirmation).data().state());
                assertEquals(2,validation.priceCalls);
                assertEquals(side==Side.BUY ? 2 : 1,kis.requests.stream().filter(r->r.startsWith("GET")).count());
                assertEquals(1,kis.requests.stream().filter(r->r.startsWith("POST")).count());
                assertTrue(kis.requests.getLast().contains("\"ORD_UNPR\":\"16000\""));
            }
        }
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

    private void receiptNotice(String number, String original, int quantity, String acceptance) throws Exception {
        String[] fields = new String[26];
        Arrays.fill(fields, "");
        fields[1]="0012345601"; fields[2]=number; fields[3]=original;
        fields[4]="02"; fields[8]="0001A0"; fields[11]="100001"; fields[12]="0";
        fields[13]="1"; fields[14]=acceptance; fields[15]="00012"; fields[16]=Integer.toString(quantity);
        try (var stream = session(owner)) {
            stream.onNotice(String.join("^", fields));
        }
    }

    private org.springframework.test.web.servlet.ResultActions recover(UUID id) throws Exception {
        var login = new AccountSession(owner, true);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, login);
        return mvc.perform(post("/api/accounts/" + account.id() + "/live-orders/" + id + "/recover")
                .session(session).header("X-CSRF-TOKEN", login.csrfToken()));
    }

    @Test void recoveryWaitsForDailyTotalsToCatchUpWithStoredFills() throws Exception {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft, NOW));
        db.update("""
                UPDATE live_orders SET broker_branch='00012', broker_order_no='0000000007', created_at=?
                WHERE id=?
                """, java.sql.Timestamp.from(NOW.minusSeconds(361)), draft.id());
        db.update("""
                INSERT INTO live_execution_notices(order_id,receipt_code,event_type,notice_time,quantity,price)
                VALUES (?, '', 'FILL', '10:00:01', 3, 69900)
                """, draft.id());

        kis.reply(200, page("00012", 2), "D");
        recover(draft.id()).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(true));
        assertEquals(State.UNKNOWN, journal.find(owner, draft.id()).orElseThrow().state());
        assertEquals(1300000, journal.buyLimits(owner, new MarketKey(order.symbol(), MarketKey.Venue.KRX, DAY)).dailyRemaining());
        assertTrue(inbox.list(owner, account).isEmpty());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM live_executions WHERE order_id=?", Integer.class, draft.id()));

        kis.reply(200, page("00012", 3), "D");
        recover(draft.id()).andExpect(jsonPath("$.data.state").value("PARTIALLY_FILLED"));
        recover(draft.id()).andExpect(jsonPath("$.data.manualReviewRequired").value(false));
        assertEquals(List.of(3L), inbox.list(owner, account).stream().map(JdbcLiveInbox.Notice::cumulative).toList());
        assertEquals(2, kis.requests.size());
    }

    @Test void conflictingRevisionNoticePreventsEvenTheParentFromAdvancing() throws Exception {
        var id = interruptedRevision(2, 8);
        var actions = new JdbcLiveActions(database);
        var parent = actions.find(owner, order.key()).orElseThrow();
        db.update("""
                INSERT INTO live_execution_notices(order_id,receipt_code,event_type,notice_time,quantity,price)
                VALUES (?, '', 'REJECTED', '10:00:01', 0, NULL)
                """, id);
        revisedRows(1, 4);
        recover(id).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(true));
        assertEquals(State.OPEN, actions.find(owner, parent.id()).orElseThrow().state());
        assertEquals(0, actions.remaining(parent));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM live_executions WHERE order_id=?", Integer.class, id));
        assertTrue(inbox.list(owner, account).isEmpty());
    }

    @Test void sellWithoutReceiptStaysLockedEvenWhenOnlyBuyExists() throws Exception {
        var sell = new LimitOrder(new Key(account, UUID.randomUUID()), order.symbol(), DAY, Side.SELL, 70000, 1);
        var draft = service.draft(sell);
        assertTrue(journal.claim(draft, NOW));
        journal.unknown(sell.key());
        kis.reply(200, page("00012", 10), "D");
        recover(draft.id()).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(true))
                .andExpect(jsonPath("$.data.reason").value("NO_MATCH"));
        db.update("""
                INSERT INTO live_pending_notices VALUES (?,'00012','0000000008','','RECEIVED','10:00:01',0,NULL)
                """, draft.id());
        kis.reply(200, page("00012", 10), "D");
        recover(draft.id()).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.reason").value("PENDING_NOTICE"));
        assertFalse(journal.claim(draft, NOW));
        assertNull(journal.find(owner, draft.id()).orElseThrow().brokerOrderNo());
        assertEquals(2, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ") && r.contains("TTTC0081R")));
    }

    @Test void lostJournalWriteRestoresExactCachedReceiptAndVerifiesDailyWithoutResubmit() throws Exception {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft, NOW));
        accepted(7);
        try (var channel = wired.channels().forUser(owner).channel(account)) {
            synchronized (channel.monitor()) {
                channel.prepare().run();
                assertInstanceOf(LiveOrderSender.Accepted.class, channel.send().apply(order));
            }
        }
        journal.unknown(order.key());
        var changed = new LimitOrder(order.key(), order.symbol(), DAY, Side.BUY, 70000, 1);
        assertTrue(wired.channels().acceptedCashReceipt(owner, new com.stock.api.order.kis.KisOrder.Cash(changed)).isEmpty());
        kis.reset();
        kis.reply(200, page("00013", 10), "D");
        recover(draft.id()).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.reason").value("RECEIPT_MISMATCH"));
        assertEquals("00012", journal.find(owner,draft.id()).orElseThrow().brokerBranch());
        kis.reply(200, page("00012", 10), "D");
        recover(draft.id()).andExpect(jsonPath("$.data.state").value("FILLED"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(false));
        assertEquals(2, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ") && r.contains("TTTC0081R")));
    }

    @Test void recoveryNeverBindsASimilarOrderWhenTheReceiptWasLost() throws Exception {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft, NOW));
        var path = "/api/accounts/" + account.id() + "/live-orders/" + draft.id() + "/recover";
        mvc.perform(post(path)).andExpect(status().isUnauthorized());
        var login = new AccountSession(owner, true);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, login);
        mvc.perform(post(path).session(session)).andExpect(status().isForbidden());
        recover(UUID.randomUUID()).andExpect(status().isForbidden());
        recover(draft.id()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORDER_UNAVAILABLE"));
        assertTrue(kis.requests.isEmpty());

        db.update("UPDATE live_orders SET created_at=? WHERE id=?", java.sql.Timestamp.from(NOW.minusSeconds(361)), draft.id());
        kis.reply(200, page("00012", 10), "D");
        recover(draft.id()).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(true))
                .andExpect(jsonPath("$.data.reason").value("BROKER_CANDIDATE"));
        assertNull(journal.find(owner, draft.id()).orElseThrow().brokerOrderNo());
        assertEquals(1300000, journal.buyLimits(owner, new MarketKey(order.symbol(), MarketKey.Venue.KRX, DAY)).dailyRemaining());
        assertTrue(inbox.list(owner, account).isEmpty());
        assertEquals(1, kis.requests.size());
        assertTrue(kis.requests.getFirst().startsWith("GET ") && kis.requests.getFirst().contains("TTTC0081R"));
    }

    @Test void receiptSurvivesFailureOfOpenCommitAndRecoveryIsReadOnlyAtBroker() throws Exception {
        var draft = service.draft(order);
        capacity(10, 10);
        db.execute("ALTER TABLE live_order_events ADD CONSTRAINT fail_open CHECK (order_id <> '"
                + draft.id() + "' OR event_type <> 'OPEN')");
        try {
            assertThrows(OutcomeUnknown.class, () -> service.submit(draft.id(), order, true));
        } finally {
            db.execute("ALTER TABLE live_order_events DROP CONSTRAINT fail_open");
        }
        var pending = journal.find(owner, draft.id()).orElseThrow();
        assertEquals(State.UNKNOWN, pending.state());
        assertEquals("0000000007", pending.brokerOrderNo());
        assertThrows(IllegalStateException.class, () -> journal.record(new LiveOrderSender.Rejected(order, "DENIED")));
        assertThrows(IllegalStateException.class, () ->
                journal.record(new LiveOrderSender.Accepted(order, "00012", "0000000008")));
        kis.reset();
        kis.reply(200, page("00012", 11), "D");
        recover(draft.id()).andExpect(status().isConflict());
        kis.reply(200, page("00012", 3).replace("0001A0", "005930"), "D");
        recover(draft.id()).andExpect(jsonPath("$.data.manualReviewRequired").value(true));
        assertEquals(State.UNKNOWN, journal.find(owner, draft.id()).orElseThrow().state());
        kis.reply(200, page("00099", 10), "F");
        kis.reply(200, page("00012", 3), "E");
        recover(draft.id()).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("PARTIALLY_FILLED"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(false));
        recover(draft.id()).andExpect(jsonPath("$.data.state").value("PARTIALLY_FILLED"));
        assertEquals(1, inbox.list(owner, account).size());
        assertEquals(3, inbox.list(owner, account).getFirst().cumulative());
        assertEquals(4, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ") && r.contains("TTTC0081R")));
        assertThrows(IllegalStateException.class, () -> service.submit(draft.id(), order, true));
        assertEquals(1, sent);
    }

    private String parentPage(int filled, int canceled) {
        return """
                {"rt_cd":"0","output1":[
                {"ord_dt":"20261224","ord_gno_brno":"00012","odno":"0000000007","orgn_odno":"0000000000",
                 "pdno":"0001A0","sll_buy_dvsn_cd":"02","ord_qty":"10","tot_ccld_qty":"%d",
                 "rmn_qty":"%d","rjct_qty":"0","cnc_cfrm_qty":"%d","cncl_yn":"%s"}]}
                """.formatted(filled, 10 - filled - canceled, canceled, canceled == 0 ? "N" : "Y");
    }

    private void observeParent(int filled, int canceled) throws Exception {
        kis.reply(200, parentPage(filled, canceled), "D");
        try (var worker = session(owner)) {
            assertTrue(worker.refresh().missing().isEmpty());
        }
    }

    private UUID interruptedRevision(Integer previousCanceled, int possibleQty) throws Exception {
        var original = service.draft(order);
        assertTrue(journal.claim(original, NOW));
        journal.record(new LiveOrderSender.Accepted(order, "00012", "0000000007"));
        try (var channels = kis.channels(resolver, vault, tokens, json, fixed)) {
            var actions = actions(channels);
            var review = actions.draft(new KisOrder.Revise(nextKey(), DAY, order.key(),
                    new KisOrder.Limit(71000), 2)).review();
            if (previousCanceled != null) observeParent(0, previousCanceled);
            freeCash(2000); // 2 shares at a 1,000 KRW increase, then the parent quantity check.
            possible(possibleQty);
            accepted(8);
            // Lose the OPEN commit after the exact child receipt has been persisted.
            db.execute("ALTER TABLE live_order_events ADD CONSTRAINT fail_open CHECK (order_id <> '"
                    + review.id() + "' OR event_type <> 'OPEN')");
            try {
                assertThrows(OutcomeUnknown.class, () -> actions.submit(review, true));
            } finally {
                db.execute("ALTER TABLE live_order_events DROP CONSTRAINT fail_open");
            }
            assertEquals(State.UNKNOWN, actions.find(review.id()).state());
            assertEquals(1, kis.requests.stream().filter(r -> r.contains("TTTC0013U")).count());
            kis.reset();
            return review.id();
        }
    }

    private void revisedRows(int filled, int canceled) {
        kis.reply(200, """
                {"rt_cd":"0","ctx_area_fk100":"fk","ctx_area_nk100":"nk","output1":[
                {"ord_dt":"20261224","ord_gno_brno":"00012","odno":"0000000008","orgn_odno":"0000000007",
                 "pdno":"0001A0","sll_buy_dvsn_cd":"02","ord_qty":"2","tot_ccld_qty":"2",
                 "rmn_qty":"0","rjct_qty":"0","cnc_cfrm_qty":"0","cncl_yn":"N"}]}
                """, "F");
        kis.reply(200, parentPage(filled, canceled), "E");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void outsideCancellationAndParentFillsCannotConfirmAnInterruptedRevision(boolean confirmed) throws Exception {
        var id = interruptedRevision(2, 8);
        if (confirmed) receiptNotice("0000000008", "0000000007", 2, "2");
        var actions = new JdbcLiveActions(database);
        var parent = actions.find(owner, order.key()).orElseThrow();
        revisedRows(2, 2);
        recover(id).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(true));
        assertEquals(0, actions.remaining(parent));
        assertThrows(IllegalStateException.class, () ->
                actions.draft(owner, new KisOrder.Cancel(nextKey(), DAY, order.key(), 1), 0, NOW));
        assertTrue(inbox.list(owner, account).isEmpty());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void onlyNewTransfersCountOnceEvenIfTheParentUpdatedBeforeRecovery(boolean confirmed) throws Exception {
        var id = interruptedRevision(2, 8);
        if (confirmed) receiptNotice("0000000008", "0000000007", 2, "2");
        assertEquals(confirmed ? 1 : 0, noticeCount(id));
        observeParent(0, 4);
        revisedRows(0, 4);
        recover(id).andExpect(jsonPath("$.data.state").value("FILLED"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(false));
        recover(id).andExpect(jsonPath("$.data.state").value("FILLED"));
        var actions = new JdbcLiveActions(database);
        assertEquals(6, actions.remaining(actions.find(owner, order.key()).orElseThrow()));
        assertEquals(1, inbox.list(owner, account).size());
        assertEquals(1, db.queryForObject("SELECT count(*) FROM live_executions WHERE order_id=?", Integer.class, id));
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
    }

    @Test void newOrderConfirmationDoesNotUseTheChangeRecoveryRule() throws Exception {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft, NOW));
        failOpenAfterReceipt(draft.id());
        receiptNotice("0000000007", "", 10, "2");
        assertEquals(1, noticeCount(draft.id()));
        kis.reply(200, page("00012", 10), "D");
        recover(draft.id()).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(true));
        assertTrue(inbox.list(owner, account).isEmpty());
    }

    @Test void confirmationCannotOverrideUnknownNoticeOnTheSameRevision() throws Exception {
        var id = interruptedRevision(2, 8);
        receiptNotice("0000000008", "0000000007", 2, "2");
        receiptNotice("0000000008", "0000000007", 2, "9");
        assertEquals(2, noticeCount(id));
        revisedRows(0, 4);
        recover(id).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(true));
        var actions = new JdbcLiveActions(database);
        assertEquals(0, actions.remaining(actions.find(owner, order.key()).orElseThrow()));
        assertTrue(inbox.list(owner, account).isEmpty());
    }

    @Test void cancelCanRecoverWhenItsRevisedParentWasConfirmedBeforeReceipt() throws Exception {
        var original = service.draft(order);
        assertTrue(journal.claim(original, NOW));
        journal.record(new LiveOrderSender.Accepted(order, "00012", "0000000007"));
        var actions = new JdbcLiveActions(database);
        var revision = new KisOrder.Revise(nextKey(), DAY, order.key(), new KisOrder.Limit(71000), 4);
        var parent = actions.draft(owner, revision, 71000, NOW);
        assertTrue(actions.claim(parent, NOW));
        actions.requireDispatch(parent, NOW, 10);
        receiptNotice("0000000008", "0000000007", 4, "2");
        assertEquals(0, noticeCount(parent.id()));
        actions.record(parent, new KisOrderAdapter.Accepted(new Reference(account, DAY, "00012", "0000000008")));
        assertEquals(1, noticeCount(parent.id()));

        var cancel = actions.draft(owner, new KisOrder.Cancel(nextKey(), DAY, revision.key(), 2), 0, NOW);
        assertTrue(actions.claim(cancel, NOW));
        actions.requireDispatch(cancel, NOW, 4);
        actions.unknown(cancel);
        db.update("UPDATE live_orders SET broker_branch='00012',broker_order_no='0000000009' WHERE id=?", cancel.id());
        kis.reply(200, """
                {"rt_cd":"0","output1":[
                {"ord_dt":"20261224","ord_gno_brno":"00012","odno":"0000000009","orgn_odno":"0000000008",
                 "pdno":"0001A0","sll_buy_dvsn_cd":"02","ord_qty":"2","tot_ccld_qty":"0",
                 "rmn_qty":"0","rjct_qty":"0","cnc_cfrm_qty":"2","cncl_yn":"Y"},
                {"ord_dt":"20261224","ord_gno_brno":"00012","odno":"0000000008","orgn_odno":"0000000007",
                 "pdno":"0001A0","sll_buy_dvsn_cd":"02","ord_qty":"4","tot_ccld_qty":"0",
                 "rmn_qty":"2","rjct_qty":"0","cnc_cfrm_qty":"2","cncl_yn":"Y"}]}
                """, "D");
        recover(cancel.id()).andExpect(jsonPath("$.data.state").value("CANCELED"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(false));
        assertEquals(2, actions.remaining(actions.find(owner, revision.key()).orElseThrow()));
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
    }

    @Test void laterObservationCannotBackfillMissingOrIncompletePreflightEvidence() throws Exception {
        var id = interruptedRevision(null, 8);
        observeParent(0, 2);
        revisedRows(0, 4);
        recover(id).andExpect(jsonPath("$.data.state").value("UNKNOWN"));
        var actions = new JdbcLiveActions(database);
        assertEquals(0, actions.remaining(actions.find(owner, order.key()).orElseThrow()));
    }

    @Test void staleParentSnapshotCannotExplainALowerBrokerChangeCapacity() throws Exception {
        var id = interruptedRevision(0, 8);
        revisedRows(2, 2);
        recover(id).andExpect(jsonPath("$.data.state").value("UNKNOWN"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void confirmedFullRejectionNeedsNoTransferUnlessAConfirmationConflicts(boolean confirmed) throws Exception {
        var id = interruptedRevision(null, 8);
        if (confirmed) receiptNotice("0000000008", "0000000007", 2, "2");
        kis.reply(200, """
                {"rt_cd":"0","ctx_area_fk100":"fk","ctx_area_nk100":"nk","output1":[
                {"ord_dt":"20261224","ord_gno_brno":"00012","odno":"0000000008","orgn_odno":"0000000007",
                 "pdno":"0001A0","sll_buy_dvsn_cd":"02","ord_qty":"2","tot_ccld_qty":"0",
                 "rmn_qty":"0","rjct_qty":"2","cnc_cfrm_qty":"0","cncl_yn":"N"}]}
                """, "F");
        kis.reply(200, parentPage(0, 2), "E");
        recover(id).andExpect(jsonPath("$.data.state").value(confirmed ? "UNKNOWN" : "REJECTED"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(confirmed));
        var actions = new JdbcLiveActions(database);
        assertEquals(confirmed ? 0 : 8, actions.remaining(actions.find(owner, order.key()).orElseThrow()));
        assertEquals(confirmed ? 0 : 1, inbox.list(owner, account).size());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void cancelRequiresBothRowsAndConfirmedParentReduction(boolean confirmed) throws Exception {
        var original = service.draft(order);
        assertTrue(journal.claim(original, NOW));
        journal.record(new LiveOrderSender.Accepted(order, "00012", "0000000007"));
        var actions = new JdbcLiveActions(database);
        var parent = actions.find(owner, order.key()).orElseThrow();
        var cancel = actions.draft(owner, new KisOrder.Cancel(nextKey(), DAY, order.key(), 4), 0, NOW);
        assertTrue(actions.claim(cancel, NOW));
        actions.requireDispatch(cancel, NOW, 10);
        actions.unknown(cancel);
        db.update("UPDATE live_orders SET broker_branch='00012',broker_order_no='0000000008' WHERE id=?", cancel.id());
        if (confirmed) receiptNotice("0000000008", "0000000007", 4, "2");
        assertEquals(confirmed ? 1 : 0, noticeCount(cancel.id()));
        String child = """
                {"rt_cd":"0","ctx_area_fk100":"fk","ctx_area_nk100":"nk","output1":[
                {"ord_dt":"20261224","ord_gno_brno":"00012","odno":"0000000008","orgn_odno":"0000000007",
                 "pdno":"0001A0","sll_buy_dvsn_cd":"02","ord_qty":"4","tot_ccld_qty":"0",
                 "rmn_qty":"0","rjct_qty":"0","cnc_cfrm_qty":"4","cncl_yn":"Y"}]}
                """;
        kis.reply(200, child, "D");
        recover(cancel.id()).andExpect(jsonPath("$.data.manualReviewRequired").value(true));
        kis.reply(200, child, "F");
        kis.reply(200, page("00012", 4), "E");
        recover(cancel.id()).andExpect(jsonPath("$.data.state").value("UNKNOWN"));
        assertEquals(0, actions.remaining(parent));
        assertTrue(inbox.list(owner, account).isEmpty());
        kis.reply(200, child, "F");
        kis.reply(200, parentPage(2, 4), "E");
        recover(cancel.id()).andExpect(jsonPath("$.data.state").value("CANCELED"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(false));
        recover(cancel.id()).andExpect(jsonPath("$.data.state").value("CANCELED"));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM live_executions WHERE order_id=?", Integer.class, cancel.id()));
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
        assertEquals(4, actions.remaining(parent));
        assertEquals(2, inbox.list(owner, account).getFirst().cumulative());
        assertEquals(State.PARTIALLY_FILLED, journal.find(owner, original.id()).orElseThrow().state());
    }

    @Test void newerLookupSupersedesAnInFlightResponseAndDisconnectPreventsCommit() throws Exception {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft, NOW));
        journal.unknown(order.key());
        db.update("UPDATE live_orders SET broker_branch='00012',broker_order_no='0000000007' WHERE id=?", draft.id());
        var entry = new JdbcLiveActions(database).find(owner, draft.id()).orElseThrow();
        var scope = new Scope(account, DAY);
        var fill = new ExecutionRecovery.Page(scope, "D", page("00012", 10));
        try (var newer = ExecutionRecovery.jdbc(scope, json, (s, c) ->
                     new ExecutionRecovery.Page(scope, "D", MockKisConfig.EMPTY), alerts::add, database);
             var earlier = ExecutionRecovery.jdbc(scope, json, (s, c) -> {
                 assertEquals(State.UNKNOWN, newer.recover(entry, () -> {}));
                 return fill;
             }, alerts::add, database);
             var disconnected = ExecutionRecovery.jdbc(scope, json, (s, c) -> {
                 accounts.disconnect(owner, account.id());
                 return fill;
             }, alerts::add, database)) {
            assertThrows(IllegalStateException.class, () -> earlier.recover(entry, () -> {}));
            assertThrows(SecurityException.class, () -> disconnected.recover(entry, () -> {}));
            assertEquals(State.UNKNOWN, journal.find(owner, draft.id()).orElseThrow().state());
            assertTrue(inbox.list(owner, account).isEmpty());
        }
    }

    private void failOpenAfterReceipt(UUID id) {
        db.execute("ALTER TABLE live_order_events ADD CONSTRAINT fail_open CHECK (order_id <> '"
                + id + "' OR event_type <> 'OPEN')");
        try {
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                    () -> journal.record(new LiveOrderSender.Accepted(order, "00012", "0000000007")));
        } finally {
            db.execute("ALTER TABLE live_order_events DROP CONSTRAINT fail_open");
        }
        journal.unknown(order.key());
        var pending = journal.find(owner, id).orElseThrow();
        assertEquals(State.UNKNOWN, pending.state());
        assertEquals("0000000007", pending.brokerOrderNo());
    }

    private int noticeCount(UUID id) {
        return db.queryForObject("SELECT count(*) FROM live_execution_notices WHERE order_id=?", Integer.class, id);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void receiptRecoveryCannotReleaseReservedCashAgainstAFill(boolean beforeReceipt) throws Exception {
        var draft = service.draft(order);
        var key = new MarketKey(order.symbol(), MarketKey.Venue.KRX, DAY);
        assertTrue(journal.claim(draft, NOW));
        if (!beforeReceipt) failOpenAfterReceipt(draft.id());
        try (var stream = session(owner)) {
            stream.onNotice(notice());
            stream.onNotice(notice());
        }
        if (beforeReceipt) failOpenAfterReceipt(draft.id());
        assertEquals(1, noticeCount(draft.id()));
        assertEquals(1300000, journal.buyLimits(owner, key).dailyRemaining());

        String refusal = page("00012", 0).replace("\"rmn_qty\":\"10\"", "\"rmn_qty\":\"0\"")
                .replace("\"rjct_qty\":\"0\"", "\"rjct_qty\":\"10\"");
        kis.reply(200, refusal, "D");
        recover(draft.id()).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.manualReviewRequired").value(true));
        assertEquals(State.UNKNOWN, journal.find(owner, draft.id()).orElseThrow().state());
        assertEquals(1300000, journal.buyLimits(owner, key).dailyRemaining());
        assertTrue(inbox.list(owner, account).isEmpty());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM live_executions WHERE order_id=?", Integer.class, draft.id()));

        kis.reply(200, page("00012", 3), "D");
        recover(draft.id()).andExpect(jsonPath("$.data.state").value("PARTIALLY_FILLED"));
        recover(draft.id()).andExpect(jsonPath("$.data.manualReviewRequired").value(false));
        assertEquals(1, inbox.list(owner, account).size());
        assertEquals(3L, inbox.list(owner, account).getFirst().cumulative());
        assertEquals(2, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
    }

    @Test void identicalOrdersDoNotInheritEachOthersEarlyNotices() throws Exception {
        var other = new LimitOrder(nextKey(), order.symbol(), DAY, Side.BUY, 70000, 10);
        var first = service.draft(order);
        var second = service.draft(other);
        assertTrue(journal.claim(first, NOW));
        assertTrue(journal.claim(second, NOW));
        try (var stream = session(owner)) {
            stream.onNotice(notice());
        }
        journal.record(new LiveOrderSender.Accepted(other, "00012", "0000000008"));
        assertEquals(0, noticeCount(second.id()));
        journal.record(new LiveOrderSender.Accepted(order, "00012", "0000000007"));
        assertEquals(1, noticeCount(first.id()));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM live_pending_notices WHERE candidate_id IN (?, ?)",
                Integer.class, first.id(), second.id()));
    }

    @Test void matchingNoticeBetweenReceiptAndOpenSurvivesReconnect() throws Exception {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft, NOW));
        failOpenAfterReceipt(draft.id());
        try (var stream = session(owner)) {
            for (String invalid : List.of(notice().replace("00012^10", "00099^10"),
                    notice().replace("0000000007", "0000000008"), notice().replace("0001A0", "005930"),
                    notice().replace("69900", "70100"), notice().replace("^02^", "^01^"),
                    notice().replace("^10^", "^11^")))
                assertThrows(IllegalArgumentException.class, () -> stream.onNotice(invalid));
            assertEquals(0, noticeCount(draft.id()));
            assertEquals(1, stream.onNotice(notice()).missing().size());
            assertEquals(1, stream.onNotice(notice()).missing().size());
            assertTrue(kis.requests.isEmpty());
        }
        assertEquals(1, noticeCount(draft.id()));
        assertTrue(inbox.list(owner, account).isEmpty());
        kis.reply(200, page("00012", 3), "D");
        recover(draft.id()).andExpect(jsonPath("$.data.state").value("PARTIALLY_FILLED"));
        recover(draft.id()).andExpect(jsonPath("$.data.state").value("PARTIALLY_FILLED"));
        assertEquals(1, noticeCount(draft.id()));
        assertEquals(1, inbox.list(owner, account).size());
        assertEquals(1, kis.requests.size());
    }

    @Test void earlyNoticesAreMatchedOnlyByTheVerifiedReceiptAfterRestart() throws Exception {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft, NOW));
        try (var stream = session(owner)) {
            stream.onNotice(notice().replace("00012^10", "00099^10").replace("69900", "69600"));
            stream.onNotice(notice().replace("0000000007", "0000000008").replace("69900", "69700"));
            stream.onNotice(notice());
            stream.onNotice(notice());
            assertThrows(IllegalArgumentException.class, () -> stream.onNotice(notice().replace("69900", "70100")));
        }
        assertEquals(0, noticeCount(draft.id()));
        String count = "SELECT count(*) FROM live_pending_notices WHERE candidate_id=?";
        assertEquals(3, db.queryForObject(count, Integer.class, draft.id()));
        assertNull(journal.find(owner, draft.id()).orElseThrow().brokerOrderNo());
        failOpenAfterReceipt(draft.id());
        assertEquals(0, db.queryForObject(count, Integer.class, draft.id()));
        assertEquals(1, noticeCount(draft.id()));
        assertEquals(69900L, db.queryForObject("SELECT price FROM live_execution_notices WHERE order_id=?",
                Long.class, draft.id()));
        assertTrue(inbox.list(owner, account).isEmpty());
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

    private final Clock fixed = Clock.fixed(NOW, ZoneOffset.UTC);

    private KisLiveActions actions(KisOrderChannels channels) {
        return new KisLiveActions(policy, resolver, new JdbcLiveActions(database), fixed,
                Duration.ofSeconds(3), reads, channels);
    }

    private void accepted(int number) {
        kis.reply("""
                {"rt_cd":"0","msg_cd":"OK","output":{"KRX_FWDG_ORD_ORGNO":"00012","ODNO":"%010d"}}
                """.formatted(number));
    }

    private void possible(int qty) {
        kis.reply(200, """
                {"rt_cd":"0","output":[{"ord_gno_brno":"00012","odno":"0000000007",
                "excg_id_dvsn_cd":"KRX","psbl_qty":"%d"}]}
                """.formatted(qty), "D");
    }

    private Key nextKey() { return new Key(account, UUID.randomUUID()); }

    @Test void marketReviewCanOnlySubmitTheExactTermsOnceAndDoesNotSendTheRiskBound() {
        try (var channels = kis.channels(resolver,vault,tokens,json,fixed)) {
            var actions = actions(channels);
            var command = new KisOrder.Cash(nextKey(),DAY,order.symbol(),Side.BUY,KisOrder.Market.INSTANCE,2);
            var review = actions.draft(command).review();
            assertEquals(90000, review.riskPrice());
            assertThrows(IllegalStateException.class, () -> actions.submit(review,false));
            var changed = new KisLiveActions.Review(review.id(),command,order.symbol(),Side.SELL,90000,review.expiresAt());
            assertThrows(IllegalStateException.class, () -> actions.submit(changed,true));
            locked = true;
            assertThrows(SecurityException.class, () -> actions.submit(review,true));
            locked = false;
            assertTrue(kis.requests.isEmpty());
            kis.reply("""
                    {"rt_cd":"0","output":{"nrcvb_buy_amt":"180000","nrcvb_buy_qty":"2"}}
                    """);
            accepted(7);
            assertEquals(State.OPEN,actions.submit(review,true).state());
            assertThrows(IllegalStateException.class, () -> actions.submit(review,true));
            assertEquals(2,kis.requests.size());
            var post = kis.requests.getLast();
            assertTrue(post.contains("TTTC0012U") && post.contains("\"ORD_UNPR\":\"0\""));
            assertFalse(post.contains("90000"));
        }
    }

    private void openParent(Side side) {
        order = new LimitOrder(nextKey(), order.symbol(), DAY, side, 70000, 10);
        var draft = service.draft(order);
        if (side == Side.BUY) capacity(10, 10);
        else sellingPower();
        service.submit(draft.id(), order, true);
        kis.reset();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void cancelSurvivesSymbolRestrictionButNotAnAccountLock(boolean removed) {
        openParent(Side.SELL);
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request);
        assertEquals(1, db.update(removed ? "DELETE FROM live_symbol_limits WHERE user_id=?"
                : "UPDATE live_symbol_limits SET max_quantity=5 WHERE user_id=?", owner));
        var parent = order.key().clientOrderId();
        var revise = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.REVISE_LIMIT,
                order.symbol(), Side.SELL, 10, 71000L, parent);
        quote("20");
        assertThrows(IllegalStateException.class, () -> controller.draft(request, account.id(), revise));

        var cancel = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.CANCEL,
                order.symbol(), Side.SELL, 10, null, parent, MarketKey.Venue.KRX, "0000000007");
        sessionWithOldBook("20");
        var review = controller.draft(request, account.id(), cancel).data().review();
        var confirmed = new LiveOrderController.Confirmation(review, true);
        kis.reset();
        db.update("UPDATE live_trading_permissions SET locked=true WHERE user_id=?", owner);
        assertThrows(SecurityException.class, () -> controller.submit(request, account.id(), review.id(), confirmed));
        assertTrue(kis.requests.isEmpty());

        db.update("UPDATE live_trading_permissions SET locked=false WHERE user_id=?", owner);
        sessionWithOldBook("20");
        possible(10);
        accepted(8);
        assertEquals(State.OPEN, controller.submit(request, account.id(), review.id(), confirmed).data().state());
        assertEquals(1, kis.requests.stream().filter(r -> r.startsWith("POST ")).count());
        assertTrue(kis.requests.getLast().contains("\"RVSE_CNCL_DVSN_CD\":\"02\""));
        assertTrue(kis.requests.getLast().contains("\"ORGN_ODNO\":\"0000000007\""));
    }

    private void sessionWithOldBook(String phase) {
        kis.reply("""
                {"rt_cd":"0","output1":{"new_mkop_cls_code":"%s","aspr_acpt_hour":"095950"},
                "output2":{"stck_shrn_iscd":"0001A0"}}
                """.formatted(phase));
    }

    @Test void cancelDoesNotNeedRecentOrderBookAtDispatch() {
        openParent(Side.SELL);
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request, Optional.empty());
        var cancel = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.CANCEL,
                order.symbol(), Side.SELL, 1, null, order.key().clientOrderId(), MarketKey.Venue.KRX, "0000000007");
        sessionWithOldBook("20");
        var review = controller.draft(request, account.id(), cancel).data().review();
        kis.reset();
        sessionWithOldBook("20");
        possible(10);
        accepted(8);
        var confirmation = new LiveOrderController.Confirmation(review, true);
        assertEquals(State.OPEN, controller.submit(request, account.id(), review.id(), confirmation).data().state());
        assertEquals(3, kis.requests.size());
        assertTrue(kis.requests.get(1).contains("TTTC0084R"));
        assertThrows(IllegalStateException.class, () -> controller.submit(request, account.id(), review.id(), confirmation));
        assertEquals(1, kis.requests.stream().filter(r -> r.startsWith("POST ")).count());
    }

    @Test void cancelStillNeedsRegularSessionAndExactBrokerMatch() {
        openParent(Side.SELL);
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request, Optional.empty());
        var cancel = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.CANCEL,
                order.symbol(), Side.SELL, 1, null, order.key().clientOrderId(), MarketKey.Venue.KRX, "0000000007");
        sessionWithOldBook("20");
        var review = controller.draft(request, account.id(), cancel).data().review();
        var confirmation = new LiveOrderController.Confirmation(review, true);
        kis.reset();
        sessionWithOldBook("30");
        var closed = assertThrows(com.stock.api.order.guard.OrderBlock.class,
                () -> controller.submit(request, account.id(), review.id(), confirmation));
        assertEquals("CANCEL_SESSION_UNAVAILABLE", closed.reason().name());
        assertEquals(1, kis.requests.size());
        sessionWithOldBook("20");
        kis.reply(200, """
                {"rt_cd":"0","output":[{"ord_gno_brno":"00012","odno":"0000000008",
                "excg_id_dvsn_cd":"KRX","psbl_qty":"1"}]}
                """, "D");
        var missing = assertThrows(com.stock.api.order.guard.OrderBlock.class,
                () -> controller.submit(request, account.id(), review.id(), confirmation));
        assertEquals("CHANGE_CAPACITY_UNAVAILABLE", missing.reason().name());
        assertBlocked(review.id());
        assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST ")));
    }

    @Test void cancelRequiresTheSelectedBrokerNumberBeforeMarketReads() {
        openParent(Side.SELL);
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request);
        kis.reset();
        for (String number : new String[] {null, "7", "0000000008"}) {
            var cancel = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.CANCEL,
                    order.symbol(), Side.SELL, 1, null, order.key().clientOrderId(), MarketKey.Venue.KRX, number);
            assertThrows(com.stock.api.order.guard.OrderBlock.class,
                    () -> controller.draft(request, account.id(), cancel));
        }
        assertTrue(kis.requests.isEmpty());
    }

    private static final String EMPTY_CANCEL_ROW = """
            {"ord_dt":"20261224","ord_gno_brno":"00012","odno":"%s","orgn_odno":"%s","ord_tmd":"%s",
             "pdno":"0001A0","sll_buy_dvsn_cd":"01","ord_qty":"1","ord_unpr":"%s","ord_dvsn_cd":"00",
             "tot_ccld_qty":"0","tot_ccld_amt":"0","rmn_qty":"0","rjct_qty":"0","cncl_cfrm_qty":"0",
             "cncl_yn":"","excg_id_dvsn_cd":"KRX"}
            """;
    private static final String ORIGINAL = EMPTY_CANCEL_ROW.formatted("0000000007", "0000000000", "134220", "70000");
    private static final String CANCELLATION = EMPTY_CANCEL_ROW.formatted("0000000008", "0000000007", "135632", "0");

    private void dailyReceipt(String rows) {
        kis.reply(200, "{\"rt_cd\":\"0\",\"output1\":[" + rows + "]}", "D");
    }

    private void receiptSession(String row) {
        dailyReceipt(row);
        kis.reply("""
                {"rt_cd":"0","output":[{"bass_dt":"20261224","opnd_yn":"Y"}]}
                """);
        sessionWithOldBook("20");
    }

    private void receiptPossible(String row) {
        kis.reply(200, "{\"rt_cd\":\"0\",\"output\":[" + row.replace("rmn_qty", "psbl_qty") + "]}", "D");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"KRX","NXT","SOR","LOCAL_NXT"})
    void receiptCancelRequiresBothReceiptsAndKeepsRoute(String source) {
        boolean local = source.equals("LOCAL_NXT");
        String venue = local ? "NXT" : source;
        if (local) {
            acceptedSell();
            db.update("UPDATE live_orders SET venue='NXT' WHERE user_id=?", owner);
        }
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request, Optional.empty());
        kis.reset();
        var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.CANCEL,
                order.symbol(), Side.SELL, 1, null, local ? order.key().clientOrderId() : null,
                LiveOrderController.Route.valueOf(venue), "0000000007");
        var row = ORIGINAL.replace("KRX", venue).replace("\"rmn_qty\":\"0\"", "\"rmn_qty\":\"1\"");
        dailyReceipt(row);
        var review = controller.draft(request, account.id(), terms).data().review();
        assertEquals(terms,review.terms());
        assertEquals(review,controller.draft(request, account.id(), terms).data().review());
        assertThrows(IllegalStateException.class, () -> controller.submit(request, account.id(), review.id(),
                new LiveOrderController.Confirmation(review,false)));
        receiptSession(row);
        receiptPossible(row);
        accepted(8);
        var confirmed = new LiveOrderController.Confirmation(review,true);
        assertEquals(State.OPEN, controller.submit(request,account.id(),review.id(),confirmed).data().state());
        assertThrows(IllegalStateException.class, () -> controller.submit(request,account.id(),review.id(),confirmed));
        assertEquals(1, kis.requests.stream().filter(r -> r.startsWith("POST ")).count());
        var posted = kis.requests.getLast();
        assertTrue(posted.contains("TTTC0013U"));
        assertTrue(posted.contains("\"EXCG_ID_DVSN_CD\":\""+venue+"\""));
        assertTrue(posted.contains("\"RVSE_CNCL_DVSN_CD\":\"02\""));
        assertTrue(posted.contains("\"ORGN_ODNO\":\"0000000007\""));
        dailyReceipt(row);
        assertEquals(State.OPEN,recoveryApi.get(request,account.id(),review.id()).data().state());
        dailyReceipt((ORIGINAL + "," + CANCELLATION).replace("KRX",venue));
        assertEquals(State.CANCELED,recoveryApi.get(request,account.id(),review.id()).data().state());
    }

    @Test void receiptCancelNeverDispatchesDifferentRouteOrStaleRemaining() {
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request, Optional.empty());
        kis.reset();
        var terms = new LiveOrderController.Terms(UUID.randomUUID(),DAY,LiveOrderController.Kind.CANCEL,
                order.symbol(),Side.SELL,1,null,null,LiveOrderController.Route.SOR,"0000000007");
        var row = ORIGINAL.replace("KRX","SOR").replace("\"rmn_qty\":\"0\"", "\"rmn_qty\":\"1\"");
        dailyReceipt(row.replace("SOR","KRX"));
        assertThrows(IllegalStateException.class, () -> controller.draft(request,account.id(),terms));
        dailyReceipt(row);
        var review = controller.draft(request,account.id(),terms).data().review();
        var confirmed = new LiveOrderController.Confirmation(review,true);
        dailyReceipt(row.replace("70000","70100"));
        assertThrows(IllegalStateException.class, () -> controller.submit(request,account.id(),review.id(),confirmed));
        receiptSession(row);
        receiptPossible(row.replace("SOR","NXT"));
        assertThrows(IllegalStateException.class, () -> controller.submit(request,account.id(),review.id(),confirmed));
        assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST ")));
        assertEquals(State.REJECTED,recoveryApi.get(request,account.id(),review.id()).data().state());
    }

    @Test void unrelatedBlankCountersAfterReconnectNeverHideSorOrImplyCancellation() {
        String open = ORIGINAL.replace("KRX","SOR").replace("0000000007","0000000009")
                .replace("\"rmn_qty\":\"0\"", "\"rmn_qty\":\"1\"");
        dailyReceipt(CANCELLATION + "," + ORIGINAL + "," + open);
        var history = reads.executeRead(owner, account.id(), new KisReadRequest.DailyOrders(DAY));
        var rows = new com.stock.api.order.OrderHistoryLinks(db).attach(owner, account.id(), history).orders();
        assertEquals(KisOrderHistory.Status.UNKNOWN,rows.getFirst().status());
        assertEquals(KisOrderHistory.Status.UNKNOWN,rows.get(1).status());
        assertFalse(rows.get(1).cancelable());
        assertEquals(KisOrderHistory.OrderVenue.SOR,rows.getLast().venue());
        assertTrue(rows.getLast().cancelable());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"SOR","NXT"})
    void afterHoursPartialBuyCancellationCannotRetryAmbiguousResponse(String venue) throws Exception {
        var request = new MockHttpServletRequest("POST", "/");
        viController(request, Optional.empty());
        kis.reset();
        var clock = Clock.fixed(Instant.parse("2026-12-24T08:00:00Z"), ZoneOffset.UTC);
        var schedule = new KrxSessions(Map.of(DAY,
                new KrxSessions.Hours(LocalTime.of(9,0),LocalTime.of(15,30))));
        try (var channels = kis.channels(resolver, vault, tokens, json, clock)) {
            var server = new LiveOrderController.Server(new LiveTradingRules(db, clock), clock, Duration.ofSeconds(3), channels);
            var market = new KrxOrderMarket(new KisQuoteSource(quotes, schedule), schedule, Optional.empty());
            var controller = new LiveOrderController(server,market,resolver,journal,database,reads);
            var terms = new LiveOrderController.Terms(UUID.randomUUID(),DAY,LiveOrderController.Kind.CANCEL,
                    order.symbol(), Side.BUY,1,null,null,LiveOrderController.Route.valueOf(venue),"0000000007");
            var row = ORIGINAL.replace("KRX",venue).replace("\"01\"","\"02\"")
                    .replace("\"ord_qty\":\"1\"","\"ord_qty\":\"3\"")
                    .replace("\"tot_ccld_qty\":\"0\"","\"tot_ccld_qty\":\"1\"")
                    .replace("\"tot_ccld_amt\":\"0\"","\"tot_ccld_amt\":\"70000\"")
                    .replace("\"rmn_qty\":\"0\"","\"rmn_qty\":\"2\"");
            dailyReceipt(row);
            var review = controller.draft(request,account.id(),terms).data().review();
            var confirmation = new LiveOrderController.Confirmation(
                    json.readValue(json.writeValueAsBytes(review),LiveOrderController.Review.class),true);
            receiptSession(row);
            receiptPossible(row);
            kis.reply(504,"","");
            assertThrows(OutcomeUnknown.class,()->controller.submit(request,account.id(),review.id(),confirmation));
            assertTrue(kis.requests.getLast().contains("\"QTY_ALL_ORD_YN\":\"N\""));
            assertEquals(State.UNKNOWN,recoveryApi.get(request,account.id(),review.id()).data().state());
            assertThrows(IllegalStateException.class,()->controller.submit(request,account.id(),review.id(),confirmation));
            var duplicate = new LiveOrderController.Terms(UUID.randomUUID(),DAY,terms.kind(),terms.symbol(),
                    terms.side(),1,null,null,terms.venue(),terms.originalOrderNo());
            dailyReceipt(row);
            assertThrows(IllegalStateException.class,()->controller.draft(request,account.id(),duplicate));
            assertEquals(1,kis.requests.stream().filter(r->r.startsWith("POST ")).count());
        }
    }

    private void sellableForExit(int qty) {
        kis.reply("""
                {"rt_cd":"0","output":{"pdno":"0001A0","ord_psbl_qty":"%d"}}
                """.formatted(qty));
    }

    private String shares(int held) {
        return PORTFOLIO.replace("\"hldg_qty\":\"5\"", "\"hldg_qty\":\""+held+"\"")
                .replace("350000", String.valueOf(held*70000));
    }

    private void position(String daily, int held, int sellable) {
        dailyReceipt(daily);
        kis.reply(shares(held));
        if (held > 0) sellableForExit(sellable);
    }

    private static final String OPEN_SOR = ORIGINAL.replace("KRX","SOR")
            .replace("\"rmn_qty\":\"0\"","\"rmn_qty\":\"1\"");
    private static final String CANCELED_SOR = (ORIGINAL+","+CANCELLATION).replace("KRX","SOR");

    private List<KisOrderHistory.Entry> linkedHistory(String rows) {
        dailyReceipt(rows);
        var history = reads.executeRead(owner, account.id(), new KisReadRequest.DailyOrders(DAY));
        return new com.stock.api.order.OrderHistoryLinks(db).attach(owner, account.id(), history).orders();
    }

    @Test void unresolvedLocalReceiptCannotBecomeAnExternalCancellation() {
        order = new LimitOrder(nextKey(), order.symbol(), DAY, Side.SELL, 70000, 1);
        var original = service.draft(order);
        assertTrue(journal.claim(original, NOW));
        failOpenAfterReceipt(original.id());
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request);
        kis.reset();
        var row = OPEN_SOR.replace("SOR", "KRX");
        var linked = linkedHistory(row).getFirst();
        assertEquals(order.key().clientOrderId(), linked.clientOrderId());
        assertFalse(linked.cancelable());
        assertFalse(linkedHistory(row.replace("00012", "00013")).getFirst().cancelable());
        var cancel = new LiveOrderController.Terms(UUID.randomUUID(),DAY,LiveOrderController.Kind.CANCEL,
                order.symbol(), Side.SELL,1,null,null,LiveOrderController.Route.KRX,"0000000007");
        dailyReceipt(row);
        assertThrows(IllegalStateException.class, () -> controller.draft(request, account.id(), cancel));
        db.update("UPDATE live_orders SET state='SUBMITTING' WHERE id=?", original.id());
        var submitting = linkedHistory(row).getFirst();
        assertEquals(original.id(), submitting.orderId());
        assertFalse(submitting.cancelable());
        dailyReceipt(row);
        assertThrows(IllegalStateException.class, () -> controller.draft(request, account.id(), cancel));
        assertFalse(kis.requests.stream().anyMatch(r -> r.startsWith("POST ")));
    }

    @Test void cancellationCannotRollBackAnEarlierFill() {
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request);
        kis.reset();
        var partial = OPEN_SOR.replace("\"ord_qty\":\"1\"", "\"ord_qty\":\"2\"")
                .replace("\"tot_ccld_qty\":\"0\"", "\"tot_ccld_qty\":\"1\"")
                .replace("\"tot_ccld_amt\":\"0\"", "\"tot_ccld_amt\":\"70000\"");
        var cancel = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.CANCEL,
                order.symbol(), Side.SELL, 1, null, null, LiveOrderController.Route.SOR, "0000000007");
        dailyReceipt(partial);
        var review = controller.draft(request, account.id(), cancel).data().review();
        receiptSession(partial);
        receiptPossible(partial);
        accepted(8);
        controller.submit(request, account.id(), review.id(), new LiveOrderController.Confirmation(review, true));
        var child = CANCELLATION.replace("KRX", "SOR").replace("\"cncl_cfrm_qty\":\"0\"", "\"cncl_cfrm_qty\":\"1\"")
                .replace("\"cncl_yn\":\"\"", "\"cncl_yn\":\"Y\"");
        var parent = partial.replace("\"cncl_cfrm_qty\":\"0\"", "\"cncl_cfrm_qty\":\"1\"")
                .replace("\"cncl_yn\":\"\"", "\"cncl_yn\":\"Y\"");
        var regressed = parent.replace("\"tot_ccld_qty\":\"1\"", "\"tot_ccld_qty\":\"0\"")
                .replace("\"tot_ccld_amt\":\"70000\"", "\"tot_ccld_amt\":\"0\"");
        assertFalse(linkedHistory(regressed + "," + child).getFirst().cancelable());
        assertEquals("OPEN", db.queryForObject("SELECT state FROM live_receipt_cancels WHERE id=?", String.class, review.id()));
        linkedHistory(parent.replace("\"rmn_qty\":\"1\"", "\"rmn_qty\":\"0\"") + "," + child);
        assertEquals("CANCELED", db.queryForObject("SELECT state FROM live_receipt_cancels WHERE id=?", String.class, review.id()));
    }

    @Test void uncertainHistoryBlocksOnlyThatSymbolsSellAll() {
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request);
        kis.reset();
        var intent = new SellAll.Intent(UUID.randomUUID(), DAY, order.symbol(), LiveOrderController.Kind.LIMIT,
                LiveOrderController.Route.KRX, 3, 70000L, null);
        position(ORIGINAL, 3, 3);
        assertEquals(SellAll.Step.CHECK_REQUIRED, controller.sellAllPlan(request, account.id(), order.symbol()).data().step());
        position(ORIGINAL, 3, 3);
        assertThrows(IllegalStateException.class, () -> controller.sellAllDraft(request, account.id(), intent));
        position(ORIGINAL.replace("0001A0","005930"), 3, 3);
        assertEquals(SellAll.Step.REVIEW_SELL, controller.sellAllPlan(request, account.id(), order.symbol()).data().step());
        assertFalse(kis.requests.stream().anyMatch(r -> r.startsWith("POST ")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "SOR,false,cncl_cfrm_qty", "KRX,true,cncl_cfrm_qty",
            "KRX,false,cnc_cfrm_qty", "KRX,true,cnc_cfrm_qty"})
    void missingCancelReceiptKeepsHistoryUsableAndRecoveryExplicit(
            String venue, boolean market, String cancellationField) {
        var request = new MockHttpServletRequest("POST", "/");
        var controller = viController(request);
        kis.reset();
        var parent = ORIGINAL.replace("KRX", venue);
        if (market) parent = parent.replace("\"ord_dvsn_cd\":\"00\"", "\"ord_dvsn_cd\":\"01\"")
                .replace("\"ord_unpr\":\"70000\"", "\"ord_unpr\":\"0\"");
        var open = parent.replace("\"rmn_qty\":\"0\"", "\"rmn_qty\":\"1\"");
        var cancel = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.CANCEL,
                order.symbol(), Side.SELL, 1, null, null, LiveOrderController.Route.valueOf(venue), "0000000007");
        dailyReceipt(open);
        var review = controller.draft(request, account.id(), cancel).data().review();
        receiptSession(open);
        receiptPossible(open);
        kis.reply(504, "", "");
        assertThrows(OutcomeUnknown.class, () -> controller.submit(request, account.id(), review.id(),
                new LiveOrderController.Confirmation(review, true)));
        String otherSymbol = venue.equals("SOR") ? order.symbol() : "005930";
        var other = OPEN_SOR.replace("0000000007", "0000000009").replace("0001A0", otherSymbol);
        var daily = (parent + "," + CANCELLATION.replace("KRX", venue) + "," + other)
                .replace("cncl_cfrm_qty", cancellationField);
        var linked = linkedHistory(daily);
        assertEquals(3, linked.size());
        for (var row : linked.subList(0, 2)) {
            assertEquals(KisOrderHistory.Status.UNKNOWN, row.status());
            assertEquals(0, row.cancelledQuantity());
            assertFalse(row.cancelable());
        }
        assertEquals(otherSymbol, linked.getLast().symbol());
        assertEquals(KisOrderHistory.Status.PENDING, linked.getLast().status());
        assertEquals(1, linked.getLast().remainingQuantity());
        assertTrue(linked.getLast().cancelable());
        position(daily, 3, 3);
        assertEquals(SellAll.Step.CHECK_REQUIRED, controller.sellAllPlan(request, account.id(), order.symbol()).data().step());
        var intent = new SellAll.Intent(UUID.randomUUID(), DAY, order.symbol(), LiveOrderController.Kind.LIMIT,
                LiveOrderController.Route.KRX, 3, 70000L, null);
        position(daily, 3, 3);
        assertThrows(IllegalStateException.class, () -> controller.sellAllDraft(request, account.id(), intent));
        int beforeRecovery = kis.requests.size();
        var result = recoveryApi.recover(request, account.id(), review.id()).data();
        assertEquals(beforeRecovery, kis.requests.size());
        assertTrue(result.manualReviewRequired());
        assertEquals(State.UNKNOWN, result.state());
        assertEquals("CANCEL_RECEIPT_MISSING", result.reason().name());
        assertEquals(1, kis.requests.stream().filter(r -> r.startsWith("POST ")).count());
    }

    @Test void sellAllRequiresConfirmedCancelAndIndependentConfirmationThenVerifiesFlatPosition() throws Exception {
        var request = new MockHttpServletRequest("POST","/");
        var controller = viController(request);
        kis.reset();
        String symbol = order.symbol();
        long id = account.id();
        var cancel = new SellAll.Intent(UUID.randomUUID(),DAY,symbol,LiveOrderController.Kind.CANCEL,
                LiveOrderController.Route.SOR,1,null,"0000000007");
        var sell = new SellAll.Intent(UUID.randomUUID(),DAY,symbol,LiveOrderController.Kind.LIMIT,
                LiveOrderController.Route.KRX,3,70000L,null);
        position(OPEN_SOR,3,2);
        assertThrows(IllegalStateException.class,()->controller.sellAllDraft(request,id,sell));
        position(OPEN_SOR,3,2);
        dailyReceipt(OPEN_SOR);
        var first = controller.sellAllDraft(request,id,cancel).data().review();
        assertEquals(1,first.terms().quantity());
        assertTrue(kis.requests.stream().noneMatch(r->r.startsWith("POST ")));
        receiptSession(OPEN_SOR);
        receiptPossible(OPEN_SOR);
        accepted(8);
        assertEquals(State.OPEN,controller.submit(request,id,first.id(),
                new LiveOrderController.Confirmation(first,true)).data().state());
        // A disappearing order and a restored sellable quantity alone are insufficient.
        position("",3,3);
        assertEquals(SellAll.Step.WAIT_FOR_CANCEL,controller.sellAllPlan(request,id,symbol).data().step());
        position(CANCELED_SOR,3,2);
        assertEquals(SellAll.Step.CHECK_REQUIRED,controller.sellAllPlan(request,id,symbol).data().step());
        assertEquals(State.CANCELED,recoveryApi.get(request,id,first.id()).data().state());
        position(CANCELED_SOR,3,3);
        price();
        kis.reply(shares(3));
        var review = controller.sellAllDraft(request,id,sell).data().review();
        assertEquals(3,review.terms().quantity());
        assertEquals(Side.SELL,review.terms().side());
        assertThrows(IllegalStateException.class,()->controller.submit(request,id,review.id(),
                new LiveOrderController.Confirmation(first,true)));
        assertEquals(1,kis.requests.stream().filter(r->r.startsWith("POST ")).count());
        position(CANCELED_SOR,3,3);
        quote("20");
        sellableForExit(3);
        quote("20");
        accepted(9);
        var confirm = new LiveOrderController.Confirmation(review,true);
        assertEquals(State.OPEN,controller.submit(request,id,review.id(),confirm).data().state());
        assertTrue(kis.requests.getLast().contains("\"ORD_QTY\":\"3\""));
        assertThrows(IllegalStateException.class,()->controller.submit(request,id,review.id(),confirm));
        position(CANCELED_SOR,3,3);
        assertEquals(SellAll.Step.WAIT_FOR_SELL,controller.sellAllPlan(request,id,symbol).data().step());
        var fill = ORIGINAL.replace("0000000007","0000000009")
                .replace("\"ord_qty\":\"1\"","\"ord_qty\":\"3\"")
                .replace("\"tot_ccld_qty\":\"0\"","\"tot_ccld_qty\":\"3\"")
                .replace("\"tot_ccld_amt\":\"0\"","\"tot_ccld_amt\":\"210000\"");
        dailyReceipt(CANCELED_SOR+","+fill);
        assertTrue(recovery.reconcile(new LiveExecutionRecovery.Target(owner,id,DAY)));
        assertEquals(State.FILLED,recoveryApi.get(request,id,review.id()).data().state());
        position(CANCELED_SOR+","+fill,0,0);
        assertEquals(SellAll.Step.NO_POSITION,controller.sellAllPlan(request,id,symbol).data().step());
        assertEquals(1,kis.requests.stream().filter(r->r.contains("TTTC0013U")).count());
        assertEquals(1,kis.requests.stream().filter(r->r.contains("TTTC0011U")).count());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={2,3,4})
    void sellAllMarketRechecksEvenAfterPositionRead(int lastQuantity) {
        var request = new MockHttpServletRequest("POST","/");
        var controller = viController(request);
        kis.reset();
        long id = account.id();
        var sell = new SellAll.Intent(UUID.randomUUID(),DAY,order.symbol(),LiveOrderController.Kind.MARKET,
                LiveOrderController.Route.KRX,3,null,null);
        position("",3,3);
        kis.reply("""
                {"rt_cd":"0","output":[{"bass_dt":"20261224","opnd_yn":"Y"}]}
                """);
        quote("20",true);
        kis.reply(shares(3));
        var review = controller.sellAllDraft(request,id,sell).data().review();
        var confirm = new LiveOrderController.Confirmation(review,true);
        position("",3,3);
        quote("20",true);
        sellableForExit(lastQuantity);
        if (lastQuantity != 3) {
            assertThrows(IllegalStateException.class,()->controller.submit(request,id,review.id(),confirm));
            assertTrue(kis.requests.stream().noneMatch(r->r.startsWith("POST ")));
            return;
        }
        quote("20",true);
        accepted(9);
        assertEquals(State.OPEN,controller.submit(request,id,review.id(),confirm).data().state());
        String posted = kis.requests.getLast();
        assertTrue(posted.contains("TTTC0011U") && posted.contains("\"ORD_QTY\":\"3\"")
                && posted.contains("\"ORD_DVSN\":\"01\"") && posted.contains("\"ORD_UNPR\":\"0\""));
    }

    @Test void sellAllRechecksPositionAfterDraftAndRefusesDifferentQuantity() {
        var request = new MockHttpServletRequest("POST","/");
        var controller = viController(request);
        kis.reset();
        var sell = new SellAll.Intent(UUID.randomUUID(),DAY,order.symbol(),LiveOrderController.Kind.LIMIT,
                LiveOrderController.Route.KRX,3,70000L,null);
        position("",2,2);
        assertThrows(IllegalStateException.class,()->controller.sellAllDraft(request,account.id(),sell));
        position("",3,3);
        openDayAndPrice();
        kis.reply(shares(3));
        var review=controller.sellAllDraft(request,account.id(),sell).data().review();
        for (int actual : List.of(0,2,4)) {
            position("",actual,actual);
            assertThrows(IllegalStateException.class,()->controller.submit(request,account.id(),review.id(),
                    new LiveOrderController.Confirmation(review,true)));
        }
        assertTrue(kis.requests.stream().noneMatch(r->r.startsWith("POST ")));
    }

    @Test void sellAllApiRequiresCsrfAndExactOrderAndPreservesExternalRoute() throws Exception {
        allowInstrument();
        var login = new AccountSession(owner,true);
        var http = new MockHttpSession();
        http.setAttribute(AccountSession.ATTRIBUTE,login);
        var url="/api/accounts/"+account.id()+"/live-orders/sell-all";
        var cancel = new SellAll.Intent(UUID.randomUUID(),DAY,order.symbol(),LiveOrderController.Kind.CANCEL,
                LiveOrderController.Route.SOR,1,null,"0000000007");
        mvc.perform(post(url+"/drafts").session(http).contentType("application/json").content(json.writeValueAsBytes(cancel)))
                .andExpect(status().isForbidden());
        position(OPEN_SOR,3,2);
        mvc.perform(get(url).param("symbol",order.symbol()).session(http)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.heldQuantity").value(3))
                .andExpect(jsonPath("$.data.sellableQuantity").value(2))
                .andExpect(jsonPath("$.data.step").value("REVIEW_CANCEL"))
                .andExpect(jsonPath("$.data.pendingSells[0].venue").value("SOR"));
        position(OPEN_SOR,3,2);
        dailyReceipt(OPEN_SOR);
        mvc.perform(post(url+"/drafts").session(http).header("X-CSRF-TOKEN",login.csrfToken())
                .contentType("application/json").content(json.writeValueAsBytes(cancel)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("DRAFT"))
                .andExpect(jsonPath("$.data.review.terms.venue").value("SOR"))
                .andExpect(jsonPath("$.data.review.terms.originalOrderNo").value("0000000007"));
        assertTrue(kis.requests.stream().noneMatch(r->r.startsWith("POST ")));
    }

    private void acceptedSell() {
        order = new LimitOrder(nextKey(), order.symbol(), DAY, Side.SELL, 70000, 1);
        var original = service.draft(order);
        assertTrue(journal.claim(original, NOW));
        journal.record(new LiveOrderSender.Accepted(order, "00012", "0000000007"));
    }

    private void acceptedSellAndCancel() {
        acceptedSell();
        var actions = new JdbcLiveActions(database);
        var child = actions.draft(owner, new KisOrder.Cancel(nextKey(), DAY, order.key(), 1), 0, NOW);
        assertTrue(actions.claim(child, NOW));
        actions.requireDispatch(child, NOW, 1);
        actions.record(child, new KisOrderAdapter.Accepted(new Reference(account, DAY, "00012", "0000000008")));
        kis.reset();
    }

    private void cancelPages() {
        kis.reply(200, """
                {"rt_cd":"0","output1":[%s],"ctx_area_fk100":"cursor","ctx_area_nk100":"second"}
                """.formatted(CANCELLATION), "F");
        var other = ORIGINAL.replace("0000000007", "0000000006").replace("\"rmn_qty\":\"0\"", "\"rmn_qty\":\"1\"");
        kis.reply(200, """
                {"rt_cd":"0","output1":[%s,%s]}
                """.formatted(other, ORIGINAL), "D");
    }

    @Test void zeroCounterCancelKeepsOtherOpenSellInDailyHistory() {
        acceptedSellAndCancel();
        cancelPages();
        var history = reads.executeRead(owner, account.id(), new KisReadRequest.DailyOrders(DAY));
        var rows = history.orders();
        assertEquals(3, rows.size());
        assertEquals(KisOrderHistory.Status.CANCELLED, rows.getFirst().status());
        assertEquals(KisOrderHistory.Status.PENDING, rows.get(1).status());
        assertEquals(1, rows.get(1).remainingQuantity());
        assertEquals(KisOrderHistory.Status.CANCELLED, rows.getLast().status());
        assertEquals(1, rows.getLast().cancelledQuantity());
        assertEquals(0, rows.getLast().filledQuantity());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
    }

    @Test void zeroCounterCancelReconcilesBothReceiptsOnceWithoutFillAlerts() throws Exception {
        acceptedSellAndCancel();
        try (var active = session(owner)) {
            for (int attempt = 0; attempt < 2; attempt++) {
                cancelPages();
                var result = active.refresh();
                assertTrue(result.missing().isEmpty());
                assertEquals(2, result.results().size());
            }
        }
        assertEquals(2, db.queryForObject("SELECT count(*) FROM live_orders WHERE account_id=? AND state='CANCELED'",
                Integer.class, account.id()));
        assertEquals(2, db.queryForObject("""
                SELECT count(*) FROM live_executions e JOIN live_orders o ON o.id=e.order_id
                WHERE o.account_id=? AND e.canceled=1 AND e.filled=0
                """, Integer.class, account.id()));
        assertTrue(inbox.list(owner, account).isEmpty());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
    }

    @Test void confirmedCancelNoticeClearsOnlyWithProvenDailyParentAndChild() throws Exception {
        acceptedSellAndCancel();
        var fields = new String[26];
        Arrays.fill(fields, "");
        fields[1]="0012345601"; fields[2]="0000000008"; fields[3]="0000000007";
        fields[4]="01"; fields[5]="2"; fields[8]="0001A0"; fields[11]="135632";
        fields[12]="0"; fields[13]="1"; fields[14]="2"; fields[15]="00012"; fields[16]="1";
        try (var active = session(owner)) {
            cancelPages();
            assertTrue(active.onNotice(String.join("^", fields)).complete());
        }
        try (var restarted = session(owner)) {
            cancelPages();
            assertTrue(restarted.refresh().complete());
            fields[14]="9"; // Unknown event must still block the report.
            cancelPages();
            assertFalse(restarted.onNotice(String.join("^", fields)).complete());
        }
        assertEquals(2, db.queryForObject("""
                SELECT count(*) FROM live_executions e JOIN live_orders o ON o.id=e.order_id
                WHERE o.account_id=? AND e.canceled=1 AND e.filled=0
                """, Integer.class, account.id()));
        assertTrue(inbox.list(owner, account).isEmpty());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
    }

    @Test void zeroCounterCancelRequiresBothAcceptedReceipts() throws Exception {
        acceptedSell();
        kis.reset();
        cancelPages();
        var history = reads.executeRead(owner, account.id(), new KisReadRequest.DailyOrders(DAY));
        var linked = new com.stock.api.order.OrderHistoryLinks(db).attach(owner, account.id(), history).orders();
        assertEquals(KisOrderHistory.Status.UNKNOWN, linked.getLast().status());
        assertFalse(linked.getLast().cancelable());
        assertTrue(linked.get(1).cancelable());
        try (var active = session(owner)) {
            cancelPages();
            assertThrows(IllegalArgumentException.class, active::refresh);
        }
        assertEquals(State.OPEN, journal.find(owner, order.key()).orElseThrow().state());
    }

    @Test void legacyZeroCountersDoNotProveCancellationEvenWithBothReceipts() throws Exception {
        acceptedSellAndCancel();
        var rows = (ORIGINAL + "," + CANCELLATION).replace("cncl_cfrm_qty", "cnc_cfrm_qty");
        var history = linkedHistory(rows);
        assertEquals(2, history.size());
        assertTrue(history.stream().allMatch(row -> row.status() == KisOrderHistory.Status.UNKNOWN
                && row.cancelledQuantity() == 0 && !row.cancelable()));
        try (var active = session(owner)) {
            dailyReceipt(rows);
            assertThrows(IllegalArgumentException.class, active::refresh);
        }
        assertEquals(2, db.queryForObject("SELECT count(*) FROM live_orders WHERE account_id=? AND state='OPEN'",
                Integer.class, account.id()));
    }

    @Test void zeroCounterCancelDoesNotOverrideConflictsOrUnrelatedRows() throws Exception {
        acceptedSellAndCancel();
        try (var active = session(owner)) {
            for (String invalid : List.of(
                    ORIGINAL, CANCELLATION, ORIGINAL + "," + CANCELLATION + "," + CANCELLATION,
                    ORIGINAL + "," + CANCELLATION.replace("0000000007", "0000000006"),
                    ORIGINAL + "," + CANCELLATION.replace("0000000008", "0000000009"),
                    ORIGINAL + "," + CANCELLATION.replace("135632", "120000"),
                    ORIGINAL + "," + CANCELLATION.replace("00012", "00013"),
                    ORIGINAL + "," + CANCELLATION.replace("KRX", "NXT"),
                    ORIGINAL + "," + CANCELLATION.replace("0001A0", "005930"),
                    ORIGINAL + "," + CANCELLATION.replace("\"ord_qty\":\"1\"", "\"ord_qty\":\"2\""),
                    ORIGINAL + "," + CANCELLATION.replace("\"cncl_yn\":\"\"", "\"cncl_yn\":\"\",\"cnc_cfrm_qty\":\"1\""),
                    ORIGINAL.replace("70000", "69900") + "," + CANCELLATION)) {
                kis.reply(200, "{\"rt_cd\":\"0\",\"output1\":[" + invalid + "]}", "D");
                assertThrows(IllegalArgumentException.class, active::refresh);
            }
        }
        assertEquals(2, db.queryForObject("SELECT count(*) FROM live_orders WHERE account_id=? AND state='OPEN'",
                Integer.class, account.id()));
        assertTrue(inbox.list(owner, account).isEmpty());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
    }

    @Test void cancelSessionMustStillBeFreshAfterWaitingForPermit() {
        openParent(Side.SELL);
        try (var channels = kis.channels(resolver, vault, tokens, json, fixed)) {
            var actions = new KisLiveActions(policy, resolver, new JdbcLiveActions(database),
                    () -> marketClock.instant(), Duration.ofSeconds(3), reads, channels);
            var review = actions.draft(new KisOrder.Cancel(nextKey(), DAY, order.key(), 1)).review();
            possible(10);
            onMarket = () -> onMarket = () -> marketClock = InstantSource.fixed(NOW.plusSeconds(3));
            var stale = assertThrows(com.stock.api.order.guard.OrderBlock.class, () -> actions.submit(review, true));
            assertEquals("CANCEL_SESSION_UNAVAILABLE", stale.reason().name());
            assertBlocked(review.id());
        }
    }

    @Test void cancelDraftRechecksAccountLockAfterMarketReads() {
        openParent(Side.SELL);
        try (var channels = kis.channels(resolver, vault, tokens, json, fixed)) {
            var actions = actions(channels);
            var cancel = new KisOrder.Cancel(nextKey(), DAY, order.key(), 10);
            onMarket = () -> locked = true;
            assertThrows(SecurityException.class, () -> actions.draftForReview(cancel));
            assertTrue(new JdbcLiveActions(database).find(owner, cancel.key()).isEmpty());
        }
    }

    private KisLiveActions.Review revise(KisLiveActions actions, long price, int qty) {
        return actions.draft(new KisOrder.Revise(nextKey(), DAY, order.key(), new KisOrder.Limit(price), qty)).review();
    }

    private void freeCash(int won) {
        kis.reply("""
                {"rt_cd":"0","output":{"nrcvb_buy_amt":"%d","nrcvb_buy_qty":"0"}}
                """.formatted(won));
    }

    @Test void fullyReservedSellNeedsOnlyChangeableShares() {
        openParent(Side.SELL);
        try (var channels = kis.channels(resolver, vault, tokens, json, fixed)) {
            var actions = actions(channels);
            var change = revise(actions, 69000, 10);
            possible(10);
            accepted(8);
            assertEquals(State.OPEN, actions.submit(change, true).state());
            assertEquals(2, kis.requests.size());
            assertTrue(kis.requests.getFirst().contains("TTTC0084R"));
            assertTrue(kis.requests.getLast().contains("TTTC0013U"));
        }
    }

    @Test void reducedBuyPriceNeedsNoFreeCashButStillRequiresChangeableQuantity() {
        openParent(Side.BUY);
        try (var channels = kis.channels(resolver, vault, tokens, json, fixed)) {
            var actions = actions(channels);
            var tooMany = revise(actions, 69000, 10);
            possible(9);
            assertThrows(IllegalStateException.class, () -> actions.submit(tooMany, true));
            assertEquals(State.REJECTED, actions.find(tooMany.id()).state());
            var change = revise(actions, 69000, 9);
            possible(9);
            accepted(8);
            assertEquals(State.OPEN, actions.submit(change, true).state());
            assertEquals(3, kis.requests.size());
        }
    }

    @Test void partialBuyRevisionRequiresOnlyTheExtraCashAndNeverRoundsDown() {
        openParent(Side.BUY);
        try (var channels = kis.channels(resolver, vault, tokens, json, fixed)) {
            var actions = actions(channels);
            var change = revise(actions, 71000, 3);
            freeCash(2999);
            possible(10);
            assertThrows(IllegalStateException.class, () -> actions.submit(change, true));
            assertEquals(State.REJECTED, actions.find(change.id()).state());
            assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST")));
            kis.reset();
            var exact = revise(actions, 71000, 3);
            freeCash(3000);
            possible(10);
            accepted(8);
            assertEquals(State.OPEN, actions.submit(exact, true).state());
            assertEquals(3, kis.requests.size());
        }
    }

    @Test void buyRevisionWithOneSharedRequestPerSecondFitsThreeSecondFreshness() {
        openParent(Side.BUY);
        try (var queue = new KisRestExecutor(Map.of("test",
                new KisRestExecutor.Policy(1, Duration.ofSeconds(1), 32, Duration.ofSeconds(3))))) {
            var rest = new KisRestTransport(queue, "test");
            try (var channels = kis.channels(resolver, vault, tokens, json, fixed, rest)) {
                var client = kis.reads(resolver, vault, tokens, json, rest, quotes);
                long start = System.nanoTime();
                marketClock = () -> NOW.plusNanos(System.nanoTime() - start);
                var actions = new KisLiveActions(policy, resolver, new JdbcLiveActions(database),
                        marketClock, Duration.ofSeconds(3), client, channels);
                var change = revise(actions, 71000, 3);
                freeCash(3000);
                possible(10);
                accepted(8);
                assertEquals(State.OPEN, actions.submit(change, true).state());
                assertEquals(3, kis.requests.size());
                assertTrue(System.nanoTime() - start >= Duration.ofSeconds(2).toNanos());
            }
        }
    }

    @Test void revisionStillBlocksAtThreeSecondsEvenWithAFreshQuote() {
        openParent(Side.BUY);
        try (var channels = kis.channels(resolver, vault, tokens, json, fixed)) {
            var actions = new KisLiveActions(policy, resolver, new JdbcLiveActions(database),
                    () -> marketClock.instant(), Duration.ofSeconds(3), reads, channels);
            var change = revise(actions, 71000, 3);
            freeCash(3000);
            possible(10);
            onMarket = () -> onMarket = () -> marketClock = InstantSource.fixed(NOW.plusSeconds(3));
            var failure = assertThrows(IllegalStateException.class, () -> actions.submit(change, true));
            assertEquals("Stale order capacity", failure.getMessage());
            assertBlocked(change.id());
        }
    }

    @Test void marketRiskBoundIsNotCreditedAsReservedCash() {
        try (var channels = kis.channels(resolver, vault, tokens, json, fixed)) {
            var actions = actions(channels);
            var original = new KisOrder.Cash(nextKey(), DAY, order.symbol(), Side.BUY, KisOrder.Market.INSTANCE, 2);
            var parent = actions.draft(original);
            kis.reply("""
                    {"rt_cd":"0","output":{"nrcvb_buy_amt":"180000","nrcvb_buy_qty":"2"}}
                    """);
            accepted(7);
            assertEquals(State.OPEN, actions.submit(parent.review(), true).state());
            kis.reset();
            var change = actions.draft(new KisOrder.Revise(nextKey(), DAY, original.key(), new KisOrder.Limit(71000), 2));
            freeCash(0);
            possible(2);
            accepted(8);
            assertThrows(IllegalStateException.class, () -> actions.submit(change.review(), true));
            assertBlocked(change.review().id());
        }
    }

    @Test void lostPermitBeforeLimitPostReleasesBuyBudget() {
        try (var queue = new KisRestExecutor(Map.of("test",
                new KisRestExecutor.Policy(1, Duration.ofMillis(5), 32, Duration.ofSeconds(3))));
             var channels = kis.channels(resolver, vault, tokens, json, fixed, new KisRestTransport(queue, "test"))) {
            var live = new KisLiveOrders(policy, resolver, journal, fixed, Duration.ofSeconds(3), reads, channels::forUser);
            var draft = live.draft(order);
            capacity(10, 10);
            onMarket = () -> onMarket = queue::close;
            assertThrows(IllegalStateException.class, () -> live.submit(draft.id(), order, true));
            assertBlocked(draft.id());
            assertEquals(3, journal.buyLimits(owner, new MarketKey(order.symbol(), MarketKey.Venue.KRX, DAY)).ordersRemaining());
        }
    }

    @Test void lostPermitBeforeChangePostReleasesOriginal() {
        openParent(Side.SELL);
        try (var queue = new KisRestExecutor(Map.of("test",
                new KisRestExecutor.Policy(1, Duration.ofMillis(5), 32, Duration.ofSeconds(3))));
             var channels = kis.channels(resolver, vault, tokens, json, fixed, new KisRestTransport(queue, "test"))) {
            var actions = actions(channels);
            var cancel = actions.draft(new KisOrder.Cancel(nextKey(), DAY, order.key(), 10)).review();
            possible(10);
            // submit checks the market twice. Invalidate the permit only after reservation.
            onMarket = () -> onMarket = queue::close;
            assertThrows(IllegalStateException.class, () -> actions.submit(cancel, true));
            assertBlocked(cancel.id());
            assertDoesNotThrow(() -> revise(actions, 69000, 10));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {-1, 0, 1})
    void cancelChecksTokenAgainAfterFinalMarketRead(int millisFromExpiry) {
        openParent(Side.SELL);
        var expiry = NOW.plusSeconds(1);
        var time = new java.util.concurrent.atomic.AtomicReference<>(NOW);
        InstantSource source = time::get;
        var clock = source.withZone(ZoneOffset.UTC);
        try (var channels = kis.channels(resolver, vault, MockKisConfig.tokenExpiringAt(expiry), json, clock)) {
            var actions = new KisLiveActions(policy, resolver, new JdbcLiveActions(database), clock,
                    Duration.ofSeconds(3), reads, channels);
            var cancel = actions.draft(new KisOrder.Cancel(nextKey(), DAY, order.key(), 10)).review();
            possible(10);
            accepted(8);
            // The second market check runs after the channel has reserved a POST permit.
            onMarket = () -> onMarket = () -> time.set(expiry.plusMillis(millisFromExpiry));
            if (millisFromExpiry < 0) {
                assertEquals(State.OPEN, actions.submit(cancel, true).state());
                assertEquals(1, kis.requests.stream().filter(r -> r.startsWith("POST")).count());
            } else {
                assertThrows(NotDispatched.class, () -> actions.submit(cancel, true));
                assertThrows(IllegalStateException.class, () -> actions.submit(cancel, true));
                assertBlocked(cancel.id());
                assertDoesNotThrow(() -> revise(actions, 69000, 10));
            }
            assertTrue(kis.requests.getFirst().contains("TTTC0084R"));
        }
    }

    @Test void unreadableCancelResponseStillBlocksParentAndResubmission() {
        openParent(Side.SELL);
        try (var channels = kis.channels(resolver, vault, tokens, json, fixed)) {
            var actions = actions(channels);
            var cancel = actions.draft(new KisOrder.Cancel(nextKey(), DAY, order.key(), 10)).review();
            possible(10);
            kis.reply(200, "{", "");
            assertThrows(OutcomeUnknown.class, () -> actions.submit(cancel, true));
            assertEquals(State.UNKNOWN, actions.find(cancel.id()).state());
            assertThrows(IllegalStateException.class, () -> actions.submit(cancel, true));
            assertThrows(IllegalStateException.class, () -> revise(actions, 69000, 10));
            assertEquals(1, kis.requests.stream().filter(r -> r.startsWith("POST")).count());
        }
    }

    private void assertBlocked(UUID id) {
        assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST")));
        assertEquals("BLOCKED", db.queryForObject(
                "SELECT rejection_code FROM live_orders WHERE id=? AND state='REJECTED'", String.class, id));
    }

    @Test void reviseAndCancelAfterRestartUsePersistedReceiptAndRecheckBothBalances() {
        var parent = service.draft(order);
        capacity(10,10);
        service.submit(parent.id(),order,true);
        kis.reset();
        try (var channels = kis.channels(resolver,vault,tokens,json,fixed)) {
            var actions = actions(channels);
            var revision = actions.draft(new KisOrder.Revise(nextKey(),DAY,order.key(),new KisOrder.Limit(71000),3));
            freeCash(3000);
            possible(10);
            accepted(8);
            assertEquals(State.OPEN,actions.submit(revision.review(),true).state());
            assertTrue(kis.requests.getLast().contains("\"RVSE_CNCL_DVSN_CD\":\"01\""));
            assertTrue(kis.requests.getLast().contains("\"ORGN_ODNO\":\"0000000007\""));
        }
        kis.reset();
        try (var channels = kis.channels(resolver,vault,tokens,json,fixed)) {
            var actions = actions(channels);
            assertThrows(IllegalStateException.class,
                    () -> actions.draft(new KisOrder.Cancel(nextKey(),DAY,order.key(),8)));
            var cancel = actions.draft(new KisOrder.Cancel(nextKey(),DAY,order.key(),7)).review();
            possible(6);
            assertThrows(IllegalStateException.class, () -> actions.submit(cancel,true));
            assertEquals(State.REJECTED,actions.find(cancel.id()).state());
            assertEquals(1,kis.requests.size());
            var smaller = actions.draft(new KisOrder.Cancel(nextKey(),DAY,order.key(),4)).review();
            possible(6);
            accepted(9);
            assertEquals(State.OPEN,actions.submit(smaller,true).state());
            assertEquals(3,kis.requests.size());
            var post = kis.requests.getLast();
            assertTrue(post.contains("TTTC0013U") && post.contains("\"RVSE_CNCL_DVSN_CD\":\"02\""));
            assertTrue(post.contains("\"QTY_ALL_ORD_YN\":\"N\""));
        }
    }

    @Test void marketSellRequiresCapacityAndUncertainResultSurvivesRestart() {
        KisLiveActions.Review review;
        try (var channels = kis.channels(resolver,vault,tokens,json,fixed)) {
            var actions = actions(channels);
            review = actions.draft(new KisOrder.Cash(nextKey(),DAY,order.symbol(),Side.SELL,KisOrder.Market.INSTANCE,2)).review();
            sellingPower();
            kis.reply(503,"{}","");
            assertThrows(OutcomeUnknown.class, () -> actions.submit(review,true));
            assertTrue(kis.requests.getLast().contains("TTTC0011U"));
        }
        try (var channels = kis.channels(resolver,vault,tokens,json,fixed)) {
            var actions = actions(channels);
            assertEquals(State.UNKNOWN,actions.find(review.id()).state());
            assertThrows(IllegalStateException.class, () -> actions.submit(review,true));
            assertEquals(2,kis.requests.size());
        }
    }

    private static final String PORTFOLIO = """
            {"rt_cd":"0","output1":[
              {"pdno":"0001A0","prdt_name":"A","hldg_qty":"5","pchs_avg_pric":"70000","prpr":"70000",
               "pchs_amt":"350000","fltt_rt":"0","evlu_pfls_amt":"0","evlu_pfls_rt":"0","evlu_amt":"350000"},
              {"pdno":"005930","prdt_name":"B","hldg_qty":"1","pchs_avg_pric":"100000","prpr":"100000",
               "pchs_amt":"100000","fltt_rt":"0","evlu_pfls_amt":"0","evlu_pfls_rt":"0","evlu_amt":"100000"}],
             "output2":[{"dnca_tot_amt":"550000","prvs_rcdl_excc_amt":"550000","tot_evlu_amt":"1000000",
               "nass_amt":"1000000","pchs_amt_smtl_amt":"450000","evlu_amt_smtl_amt":"450000","evlu_pfls_smtl_amt":"0"}]}
            """;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "0001A0,BUY,2,70000",
            "0001A0,SELL,1,70001",
            "005930,BUY,1,70000"
    })
    void limitDraftRequiresAllowedSymbolQuantityAndTickBeforeBalance(String symbol, Side side,
                                                                   long quantity, long price) throws Exception {
        allowInstrument();
        db.update("UPDATE live_symbol_limits SET max_quantity=1 WHERE user_id=?",owner);
        var session = new MockHttpSession();
        var member = new AccountSession(owner, true);
        session.setAttribute(AccountSession.ATTRIBUTE, member);
        var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.LIMIT,
                symbol, side, quantity, price, null);
        kis.reply(PORTFOLIO);
        mvc.perform(post("/api/accounts/"+account.id()+"/live-orders/drafts")
                .session(session).header("X-CSRF-TOKEN",member.csrfToken())
                .contentType("application/json").content(json.writeValueAsBytes(terms)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORDER_UNAVAILABLE"))
                .andExpect(jsonPath("$.reason").value(quantity > 1 ? "QUANTITY_LIMIT"
                        : price == 70001 ? "INVALID_TICK" : "SYMBOL_NOT_ALLOWED"));
        assertTrue(kis.requests.isEmpty());
        assertTrue(journal.find(owner,new Key(account,terms.clientOrderId())).isEmpty());
    }

    @Test void limitDraftRechecksSymbolRulesAfterBalanceAndOnSubmit() {
        var request = new MockHttpServletRequest();
        var controller = viController(request);
        price();
        var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.LIMIT,
                order.symbol(), Side.BUY, 2, 70000L, null);
        String update = "UPDATE live_symbol_limits SET max_quantity=? WHERE user_id=?";
        kis.reply(() -> {
            db.update(update,1,owner);
            return PORTFOLIO;
        });
        assertThrows(IllegalStateException.class, () -> controller.draft(request, account.id(), terms));
        assertTrue(journal.find(owner,new Key(account,terms.clientOrderId())).isEmpty());

        db.update(update,2,owner);
        price();
        kis.reply(PORTFOLIO);
        var review = controller.draft(request, account.id(), terms).data().review();
        db.update(update,1,owner);
        quote("20");
        var confirmed = new LiveOrderController.Confirmation(review,true);
        var blocked = assertThrows(IllegalStateException.class,
                () -> controller.submit(request,account.id(),review.id(),confirmed));
        assertEquals("Invalid symbol, price or quantity",blocked.getMessage());
        assertEquals(State.DRAFT,journal.find(owner,review.id()).orElseThrow().state());
        assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST ")));
    }

    @org.springframework.test.annotation.DirtiesContext // Isolate the cached trading calendar.
    @Test void limitReviewRepricesExistingSharesAndFreezesFirstBalanceForRetryAndSubmit() throws Exception {
        allowInstrument();
        var session = new MockHttpSession();
        var member = new AccountSession(owner, true);
        session.setAttribute(AccountSession.ATTRIBUTE, member);
        String endpoint = "/api/accounts/" + account.id() + "/live-orders";
        String terms = """
                {"clientOrderId":"%s","tradingDay":"2026-12-24","kind":"LIMIT",
                 "symbol":"0001A0","side":"BUY","quantity":2,"limitPrice":71000}
                """.formatted(UUID.randomUUID());
        openDayAndPrice();
        kis.reply(PORTFOLIO);
        var postDraft = post(endpoint+"/drafts").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                .contentType("application/json").content(terms);
        var result = mvc.perform(postDraft).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.review.expectedAmount").value(142000))
                .andExpect(jsonPath("$.data.review.estimatedPrice").value(71000))
                .andExpect(jsonPath("$.data.review.projectedWeightPercent").value(49.45)).andReturn();
        var review = json.readTree(result.getResponse().getContentAsString()).at("/data/review");
        String path = endpoint + "/" + review.path("id").asString();
        mvc.perform(postDraft).andExpect(status().isOk()).andExpect(content().json(result.getResponse().getContentAsString()));
        mvc.perform(get(path).session(session)).andExpect(status().isOk())
                .andExpect(content().json(result.getResponse().getContentAsString()));
        assertEquals(3,kis.requests.size());
        assertTrue(kis.requests.getLast().contains("TTTC8434R"));
        for (String tampered : List.of(review.toString().replace("142000","142001"),
                review.toString().replace("49.45","49.46"))) {
            mvc.perform(post(path+"/submit").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                    .contentType("application/json").content("{\"review\":"+tampered+",\"confirmed\":true}"))
                    .andExpect(status().isConflict());
        }
        assertEquals(3,kis.requests.size());
    }

    @Test void unpricedHoldingsAndInsufficientSharesNeverBecomeInventedWeights() {
        kis.reply(MockKisConfig.EMPTY);
        kis.reply(PORTFOLIO);
        kis.reply(PORTFOLIO.replace("450000","460000"));
        kis.reply(PORTFOLIO);
        for (var candidate : List.of(
                new LimitOrder(nextKey(),order.symbol(),DAY,Side.BUY,70000,1),
                new LimitOrder(nextKey(),order.symbol(),DAY,Side.SELL,70000,6),
                new LimitOrder(nextKey(),order.symbol(),DAY,Side.SELL,70000,1),
                new LimitOrder(nextKey(),order.symbol(),DAY,Side.BUY,70000,8))) {
            var saved = service.draftForReview(candidate);
            var preview = new JdbcLiveActions(database).find(owner,saved.id()).orElseThrow().preview();
            assertEquals(70000L, preview.estimatedPrice());
            assertNull(preview.projectedWeightPercent());
        }
        kis.reply("{}");
        assertThrows(ResponseStatusException.class, () -> service.draftForReview(order));
        assertTrue(journal.find(owner,order.key()).isEmpty());
    }

    @Test void fullSaleIsZeroAndFirstPurchasePreservesOtherHoldings() {
        var journal = new JdbcLiveActions(database);
        kis.reply(PORTFOLIO);
        var sale = service.draftForReview(new LimitOrder(nextKey(),order.symbol(),DAY,Side.SELL,70000,5));
        assertEquals("0.00", journal.find(owner,sale.id()).orElseThrow().preview().projectedWeightPercent().toPlainString());
        kis.reply(PORTFOLIO);
        var buy = service.draftForReview(new LimitOrder(nextKey(),"000660",DAY,Side.BUY,70000,2));
        assertEquals("14.00", journal.find(owner,buy.id()).orElseThrow().preview().projectedWeightPercent().toPlainString());
    }

    @Test void revisedQuantityAloneIsProjectedAndCancellationHasNoFillEstimate() {
        var parent = service.draft(order);
        capacity(10,10);
        service.submit(parent.id(),order,true);
        kis.reset();
        try (var channels = kis.channels(resolver,vault,tokens,json,fixed)) {
            var actions = actions(channels);
            for (var price : List.<KisOrder.Price>of(new KisOrder.Limit(71000), KisOrder.Market.INSTANCE)) {
                kis.reply(PORTFOLIO);
                var revision = actions.draftForReview(new KisOrder.Revise(nextKey(), DAY, order.key(), price, 2));
                var preview = revision.preview();
                assertEquals(price instanceof KisOrder.Limit ? 71000 : 70000, preview.estimatedPrice());
                assertEquals(price instanceof KisOrder.Limit ? "49.45" : "49.00",
                        preview.projectedWeightPercent().toPlainString());
            }
            var cancel = actions.draftForReview(new KisOrder.Cancel(nextKey(),DAY,order.key(),2));
            assertNull(cancel.preview().estimatedPrice());
            assertNull(cancel.preview().projectedWeightPercent());
            assertEquals(2,kis.requests.size());
        }
    }

    private void quote(String code) { quote(code, false); }

    private void openDayAndPrice() {
        kis.reply("""
                {"rt_cd":"0","output":[{"bass_dt":"20261224","opnd_yn":"Y"}]}
                """);
        price();
    }

    private void price() {
        kis.reply("""
                {"rt_cd":"0","output":{"stck_shrn_iscd":"0001A0","stck_prpr":"70000","stck_oprc":"70000",
                "stck_hgpr":"71000","stck_lwpr":"69000","acml_vol":"32","temp_stop_yn":"N",
                "stck_mxpr":"90000","stck_llam":"50000"}}
                """);
    }

    private void quote(String code, boolean marketPrice) { quote(code, marketPrice, fixed); }

    private void quote(String code, boolean marketPrice, Clock clock) {
        price();
        if (marketPrice) kis.reply("""
                {"rt_cd":"0","output":[{"mksc_shrn_iscd":"0001A0","bsop_date":"20261224",
                 "cntg_vi_hour":"093000","vi_cncl_hour":"093200","vi_cls_code":"N"}]}
                """);
        else kis.reply("{\"rt_cd\":\"0\",\"output\":[]}");
        sessionReply(code, clock);
    }

    private void sessionReply(String code, Clock clock) {
        // Generate the KST book time when the shared queue actually hands off this read.
        kis.reply(() -> """
                {"rt_cd":"0","output1":{"new_mkop_cls_code":"%s","aspr_acpt_hour":"%s"},
                "output2":{"stck_shrn_iscd":"0001A0"}}
                """.formatted(code, java.time.format.DateTimeFormatter.ofPattern("HHmmss")
                        .withZone(ZoneId.of("Asia/Seoul")).format(clock.instant())));
    }

    private static Clock budgetClock() {
        // Keep the real rate limiter, but align the order clock with the stub's HHmmss quotes.
        // Sub-second HTTP jitter otherwise puts a three-window wait on either side of the cutoff.
        return Clock.tick(Clock.offset(Clock.systemUTC(), Duration.between(Instant.now(), NOW)), Duration.ofSeconds(1));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 3})
    void revisionWithRealMarketReadsSharesOneBudgetAndBlocksStaleDispatch(int calls) {
        allowInstrument();
        openParent(Side.BUY);
        var request = new MockHttpServletRequest();
        var login = new AccountSession(owner, true);
        request.getSession().setAttribute(AccountSession.ATTRIBUTE, login);
        request.setAttribute(AccountSession.ATTRIBUTE, login);
        var schedule = new KrxSessions(Map.of(DAY,
                new KrxSessions.Hours(LocalTime.of(9, 0), LocalTime.of(15, 30))));
        var clock = budgetClock();
        try (var queue = new KisRestExecutor(Map.of("shared",
                new KisRestExecutor.Policy(calls, Duration.ofSeconds(1), 32, Duration.ofSeconds(3))))) {
            var rest = new KisRestTransport(queue, "shared");
            var sharedQuotes = kis.quotes(json, rest);
            MockKisConfig.prepareQuotes(sharedQuotes, kis);
            var client = kis.reads(resolver, vault, tokens, json, rest, sharedQuotes);
            var market = new KrxOrderMarket(new KisQuoteSource(sharedQuotes, schedule), schedule, Optional.of(new Wiring().testFeed()));
            try (var channels = kis.channels(resolver, vault, tokens, json, clock, rest)) {
                var server = new LiveOrderController.Server(new LiveTradingRules(db, clock),
                        clock, Duration.ofSeconds(3), channels);
                var controller = new LiveOrderController(server, market, resolver, journal, database, client);
                var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.REVISE_LIMIT,
                        order.symbol(), Side.BUY, 3, 71000L, order.key().clientOrderId());
                kis.reply("""
                        {"rt_cd":"0","output":[{"bass_dt":"20261224","opnd_yn":"Y"}]}
                        """);
                quote("20", false, clock);
                kis.reply(PORTFOLIO);
                LiveOrderController.Review review;
                if (calls == 1) {
                    // The added VI read can exhaust the quote age before the portfolio read.
                    var stale = assertThrows(IllegalStateException.class,
                            () -> controller.draft(request, account.id(), terms));
                    assertEquals("Stale or interrupted market", stale.getMessage());
                    assertEquals(4, kis.requests.size());
                    assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET")));
                    // Isolate submission with a previously reviewed draft. Retain the same shared budget
                    // for every controller read and the POST reservation in submit.
                    var draft = actions(channels).draftForReview(new KisOrder.Revise(
                            new Key(account, terms.clientOrderId()), DAY, order.key(), new KisOrder.Limit(71000), 3));
                    review = recoveryApi.get(request, account.id(), draft.review().id()).data().review();
                } else {
                    review = controller.draft(request, account.id(), terms).data().review();
                }
                var confirmed = new LiveOrderController.Confirmation(review, true);
                kis.reset();
                quote("20", false, clock);
                freeCash(3000);
                quote("20", false, clock);
                possible(10);
                accepted(8);
                if (calls == 1) {
                    var stale = assertThrows(IllegalStateException.class,
                            () -> controller.submit(request, account.id(), review.id(), confirmed));
                    assertEquals("Stale or interrupted market", stale.getMessage());
                    assertEquals(3, kis.requests.size());
                    // Price, VI and session exhausted the time budget before the journal claim.
                    assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST")));
                    assertEquals(State.DRAFT, actions(channels).find(review.id()).state());
                } else {
                    assertEquals(State.OPEN, controller.submit(request, account.id(), review.id(), confirmed).data().state());
                    assertEquals(1, kis.requests.stream().filter(r -> r.startsWith("POST")).count());
                }
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1,3,false", "2,3,false", "3,2,false", "3,3,true"})
    void liveStartupChecksActualOrderLaneBeforeAnyRead(int calls, int seconds, boolean supported) {
        try (var queue = new KisRestExecutor(Map.of("shared",
                new KisRestExecutor.Policy(calls, Duration.ofSeconds(1), 32, Duration.ofSeconds(3))));
             var channels = kis.channels(resolver, vault, tokens, json, fixed, new KisRestTransport(queue, "shared"))) {
            var server = new LiveOrderController.Server(wired.rules(), fixed, Duration.ofSeconds(seconds), channels);
            new ApplicationContextRunner()
                    .withPropertyValues("spring.profiles.active=local", "orders.live.enabled=true")
                    .withBean(LiveOrderController.class, () ->
                            new LiveOrderController(server, marketData, resolver, journal, database, reads))
                    .run(context -> {
                        if (supported) {
                            assertNull(context.getStartupFailure());
                            assertNotNull(context.getBean(LiveOrderController.class));
                        } else {
                            Throwable failure = context.getStartupFailure();
                            assertNotNull(failure);
                            while (failure.getCause() != null) failure = failure.getCause();
                            assertInstanceOf(IllegalStateException.class, failure);
                            assertTrue(failure.getMessage().contains("KIS_REST_CALLS_PER_SECOND"));
                        }
                        assertTrue(kis.requests.isEmpty());
                    });
        }
    }

    // Direct construction deliberately skips Spring startup to retain the original 1/s failure
    // as a regression test for the independent, last-moment freshness checks.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1,1", "3,1", "3,2"})
    void newLimitBuyWithSharedRestBudget(int calls, int quantity) {
        allowInstrument();
        var request = new MockHttpServletRequest("POST", "/");
        var login = new AccountSession(owner, true);
        request.getSession().setAttribute(AccountSession.ATTRIBUTE, login);
        request.setAttribute(AccountSession.ATTRIBUTE, login);
        var schedule = new KrxSessions(Map.of(DAY,
                new KrxSessions.Hours(LocalTime.of(9, 0), LocalTime.of(15, 30))));
        var clock = budgetClock();
        try (var queue = new KisRestExecutor(Map.of("shared",
                new KisRestExecutor.Policy(calls, Duration.ofSeconds(1), 32, Duration.ofSeconds(3))))) {
            var rest = new KisRestTransport(queue, "shared");
            var sharedQuotes = kis.quotes(json, rest);
            MockKisConfig.prepareQuotes(sharedQuotes, kis);
            var client = kis.reads(resolver, vault, tokens, json, rest, sharedQuotes);
            var market = new KrxOrderMarket(new KisQuoteSource(sharedQuotes, schedule), schedule, Optional.of(new Wiring().testFeed()));
            try (var channels = kis.channels(resolver, vault, tokens, json, clock, rest)) {
                var server = new LiveOrderController.Server(wired.rules(),
                        clock, Duration.ofSeconds(3), channels);
                var controller = new LiveOrderController(server, market, resolver, journal, database, client);
                var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.LIMIT,
                        order.symbol(), Side.BUY, quantity, 70000L, null);
                openDayAndPrice();
                kis.reply(PORTFOLIO);
                var review = controller.draft(request, account.id(), terms).data().review();
                var confirmed = new LiveOrderController.Confirmation(review, true);
                kis.reset();
                quote("20", false, clock);
                for (int unit : new int[]{90000,70000}) {
                    kis.reply("""
                            {"rt_cd":"0","output":{"nrcvb_buy_amt":"%d","ord_psbl_cash":"%d",
                            "nrcvb_buy_qty":"%d","psbl_qty_calc_unpr":"%d"}}
                            """.formatted(quantity * 80000, quantity * 80000, unit == 90000 ? quantity - 1 : quantity, unit));
                }
                if (quantity > 1) quote("20", false, clock);
                accepted(7);
                if (calls == 1) {
                    var stale = assertThrows(IllegalStateException.class,
                            () -> controller.submit(request, account.id(), review.id(), confirmed));
                    assertEquals("KRX_STALE", assertInstanceOf(KrxOrderMarket.ManualBlocked.class, stale).code);
                    assertEquals(3, kis.requests.size());
                    // Price, VI and session exhausted the time budget before the journal claim.
                    assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST")));
                    assertEquals(State.DRAFT, journal.find(owner, review.id()).orElseThrow().state());
                } else {
                    assertEquals(State.OPEN, controller.submit(request, account.id(), review.id(), confirmed).data().state());
                    assertTrue(kis.requests.getLast().contains("\"ORD_QTY\":\"" + quantity + "\""));
                    assertEquals(quantity == 1 ? 5 : 8, kis.requests.stream().filter(r -> r.startsWith("GET")).count());
                    assertEquals(1, kis.requests.stream().filter(r -> r.startsWith("POST")).count());
                }
            }
        }
    }

    private LiveOrderController viController(MockHttpServletRequest request) {
        return viController(request, Optional.of(new Wiring().testFeed()));
    }

    private LiveOrderController viController(MockHttpServletRequest request, Optional<LiveMarketHealth> feed) {
        allowInstrument();
        var login = new AccountSession(owner, true);
        request.getSession().setAttribute(AccountSession.ATTRIBUTE, login);
        request.setAttribute(AccountSession.ATTRIBUTE, login);
        // Do not share the cached trading day with other tests.
        var schedule = new KrxSessions(Map.of(DAY,
                new KrxSessions.Hours(LocalTime.of(9, 0), LocalTime.of(15, 30))));
        var market = new KrxOrderMarket(new KisQuoteSource(quotes, schedule), schedule, feed);
        kis.reply("""
                {"rt_cd":"0","output":[{"bass_dt":"20261224","opnd_yn":"Y"}]}
                """);
        return new LiveOrderController(wired, market, resolver, journal, database, reads);
    }

    @Test void marketDraftDistinguishesNoHistoryFromIncompleteOrInvalidEvidence() {
        var request = new MockHttpServletRequest();
        openParent(Side.SELL);
        var controller = viController(request);
        String released = """
                {"mksc_shrn_iscd":"0001A0","bsop_date":"20261224",
                 "cntg_vi_hour":"093000","vi_cncl_hour":"093200","vi_cls_code":"N"}
                """;
        record Snapshot(String rows, String continuation, String error, boolean noHistory) {}
        for (var sample : List.of(
                new Snapshot("[]", "", "VI_UNCONFIRMED", true),
                new Snapshot("null", "", "VI_UNCONFIRMED", false),
                new Snapshot("[{}," + released + "]", "", "VI_UNCONFIRMED", false),
                new Snapshot("[" + released + "]", "M", "VI_UNCONFIRMED", false),
                new Snapshot("[" + released.replace("093200","000000").replace("N","Y") + "]",
                        "", "VI_ACTIVE", false))) {
            price();
            kis.reply(200, "{\"rt_cd\":\"0\",\"output\":" + sample.rows() + "}", sample.continuation());
            var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.REVISE_MARKET,
                    order.symbol(), Side.SELL, 2, null, order.key().clientOrderId());
            var blocked = assertThrows(KrxOrderMarket.InterruptedMarket.class,
                    () -> controller.draft(request, account.id(), terms));
            var error = controller.interrupted(blocked);
            assertEquals(409, error.status());
            assertEquals(sample.error(), error.code());
            assertEquals(sample.noHistory(), error.message().contains("이력이 없어"));
            assertTrue(kis.requests.getLast().contains("FHPST01390000"));
            assertTrue(kis.requests.getLast().contains("FID_INPUT_ISCD=0001A0"));
            assertTrue(kis.requests.getLast().contains("FID_INPUT_DATE_1=20261224"));
        }
        assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST")));
    }

    @Test void marketDispatchDoesNotReuseReleaseWhenLastViReadIsEmpty() {
        var request = new MockHttpServletRequest();
        var controller = viController(request);
        var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.MARKET,
                order.symbol(), Side.SELL, 2, null, null);
        quote("20", true);
        kis.reply(PORTFOLIO);
        var review = controller.draft(request, account.id(), terms).data().review();
        quote("20", true);
        sellingPower();
        price();
        kis.reply("""
                {"rt_cd":"0","output":[]}
                """);
        var confirmed = new LiveOrderController.Confirmation(review, true);
        var blocked = assertThrows(KrxOrderMarket.InterruptedMarket.class,
                () -> controller.submit(request, account.id(), review.id(), confirmed));
        assertEquals("VI_UNCONFIRMED", controller.interrupted(blocked).code());
        assertEquals(3, kis.requests.stream().filter(r -> r.contains("FHPST01390000")).count());
        assertBlocked(review.id());
    }

    @Test void swaggerDocumentsSessionLockAndReceiptRecoveryErrors() throws Exception {
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn();
        var paths = json.readTree(result.getResponse().getContentAsByteArray()).path("paths");
        for (String suffix : List.of("/drafts", "/{id}/submit", "/{id}/recover")) {
            var responses = paths.path("/api/accounts/{accountId}/live-orders" + suffix).at("/post/responses");
            boolean recovery = suffix.endsWith("/recover");
            var error = responses.path(recovery ? "409" : "403");
            assertTrue(responses.has("200"));
            assertEquals("#/components/schemas/ApiError", error.at("/content/application~1json/schema/$ref").asString());
            assertTrue(error.path("description").asString().contains(recovery ? "ORDER_UNAVAILABLE" : "ORDER_LOCKED"));
        }
    }

    @Test void swaggerDocumentsViConflictsOnBothMarketOrderSteps() throws Exception {
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn();
        var paths = json.readTree(result.getResponse().getContentAsByteArray()).path("paths");
        for (String suffix : List.of("/drafts", "/{id}/submit")) {
            var responses = paths.path("/api/accounts/{accountId}/live-orders" + suffix).at("/post/responses");
            assertTrue(responses.has("200"));
            var conflict = responses.path("409");
            assertEquals("#/components/schemas/ApiError",
                    conflict.at("/content/application~1json/schema/$ref").asString());
            String description = conflict.path("description").asString();
            for (String detail : List.of("VI_ACTIVE", "VI_UNCONFIRMED", "output=[]", "발동 중", "당일 이력"))
                assertTrue(description.contains(detail), suffix + " missing " + detail);
        }
    }

    private void assertViConflicts(MockHttpSession session, AccountSession member, String path, String body)
            throws Exception {
        for (boolean active : List.of(false, true)) {
            price();
            kis.reply(active ? """
                    {"rt_cd":"0","output":[{"mksc_shrn_iscd":"0001A0","bsop_date":"20261224",
                     "cntg_vi_hour":"093000","vi_cncl_hour":"000000","vi_cls_code":"Y"}]}
                    """ : """
                    {"rt_cd":"0","output":[]}
                    """);
            mvc.perform(post(path).session(session).header("X-CSRF-TOKEN",member.csrfToken())
                    .contentType("application/json").content(body)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.status").value(409))
                    .andExpect(jsonPath("$.code").value(active ? "VI_ACTIVE" : "VI_UNCONFIRMED"));
            assertTrue(kis.requests.getLast().contains("FHPST01390000"));
            assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST")));
        }
    }

    @org.springframework.test.annotation.DirtiesContext // Isolate the cached trading calendar.
    @Test void liveApiChecksSessionCsrfExactTermsAndExplicitConfirmationBeforeMarketPost() throws Exception {
        allowInstrument();
        var session = new MockHttpSession();
        var member = new AccountSession(owner, true);
        session.setAttribute(AccountSession.ATTRIBUTE, member);
        String endpoint = "/api/accounts/" + account.id() + "/live-orders";
        String terms = """
                {"clientOrderId":"%s","tradingDay":"2026-12-24","kind":"MARKET",
                 "symbol":"0001A0","side":"SELL","quantity":2}
                """.formatted(UUID.randomUUID());
        mvc.perform(post(endpoint+"/drafts").contentType("application/json").content(terms))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(endpoint+"/drafts").session(session).contentType("application/json").content(terms))
                .andExpect(status().isForbidden());
        assertTrue(kis.requests.isEmpty());
        kis.reply("""
                {"rt_cd":"0","output":[{"bass_dt":"20261224","opnd_yn":"Y"}]}
                """);
        assertViConflicts(session, member, endpoint+"/drafts", terms);
        assertEquals(5,kis.requests.size()); // Calendar plus two price/VI pairs.
        assertTrue(kis.requests.stream().allMatch(r -> r.contains("Bearer market-token")));
        assertTrue(kis.requests.getFirst().contains("BASS_DT=20261224"));
        assertTrue(kis.requests.getFirst().contains("CTCA0903R"));
        kis.reset();
        quote("20", true);
        kis.reply(PORTFOLIO);
        var result = mvc.perform(post(endpoint+"/drafts").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                .contentType("application/json").content(terms)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.review.estimatedPrice").value(70000))
                .andExpect(jsonPath("$.data.review.riskPrice").value(90000))
                .andExpect(jsonPath("$.data.review.expectedAmount").value(140000))
                .andExpect(jsonPath("$.data.review.projectedWeightPercent").value(21))
                .andExpect(jsonPath("$.data.state").value("DRAFT")).andReturn();
        var review = json.readTree(result.getResponse().getContentAsString()).at("/data/review");
        var path = endpoint + "/" + review.path("id").asString();
        String body = "{\"review\":" + review + ",\"confirmed\":true}";
        for (String invalid : List.of(body.replace("SELL","BUY"),body.replace("true","false"))) {
            mvc.perform(post(path+"/submit").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                    .contentType("application/json").content(invalid)).andExpect(status().isConflict());
        }
        assertEquals(4,kis.requests.size());
        assertTrue(kis.requests.subList(0, 3).stream().allMatch(r -> r.contains("Bearer market-token")));
        assertTrue(kis.requests.get(3).contains("Bearer sample-token"));
        assertTrue(kis.requests.get(2).contains("FHKST01010200"));
        assertTrue(kis.requests.get(2).contains("FID_COND_MRKT_DIV_CODE=J"));
        assertViConflicts(session, member, path+"/submit", body);
        kis.reset();
        quote("20", true);
        sellingPower();
        quote("20", true);
        accepted(7);
        mvc.perform(post(path+"/submit").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                .contentType("application/json").content(body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("OPEN"));
        mvc.perform(get(path).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.review.terms.side").value("SELL"));
        mvc.perform(post(path+"/submit").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                .contentType("application/json").content(body)).andExpect(status().isConflict());
        assertEquals(8,kis.requests.size());
        assertEquals(2,kis.requests.stream().filter(x -> x.contains("FHPST01390000")).count());
        assertTrue(kis.requests.getLast().contains("TTTC0011U"));
        assertTrue(kis.requests.getLast().contains("Bearer sample-token"));

        // A second order enters closing auction while the capacity read is in progress.
        var limit = """
                {"clientOrderId":"%s","tradingDay":"2026-12-24","kind":"LIMIT",
                 "symbol":"0001A0","side":"SELL","quantity":2,"limitPrice":70000}
                """.formatted(UUID.randomUUID());
        price();
        kis.reply(MockKisConfig.EMPTY);
        var draft = mvc.perform(post(endpoint+"/drafts").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                .contentType("application/json").content(limit)).andExpect(status().isOk()).andReturn();
        var limitReview = json.readTree(draft.getResponse().getContentAsString()).at("/data/review");
        quote("20");
        sellingPower();
        quote("21");
        mvc.perform(post(endpoint+"/"+limitReview.path("id").asString()+"/submit").session(session)
                .header("X-CSRF-TOKEN",member.csrfToken()).contentType("application/json")
                .content("{\"review\":"+limitReview+",\"confirmed\":true}")).andExpect(status().isConflict());
        assertEquals(1,kis.requests.stream().filter(x -> x.startsWith("POST ")).count());
        assertEquals(0,kis.requests.stream().filter(x -> x.contains("CTCA0903R")).count());
        assertTrue(kis.requests.getLast().contains("FHKST01010200"));
        verifyRelockAndLateInterruption(session,member,endpoint,terms.replace(
                json.readTree(terms).get("clientOrderId").asString(),UUID.randomUUID().toString()));
    }

    private void verifyRelockAndLateInterruption(MockHttpSession session, AccountSession member,
                                                  String endpoint, String terms) throws Exception {
        // The calendar is still cached for the same Seoul day. Start a fresh quote and portfolio.
        kis.reset();
        quote("20",true);
        kis.reply(PORTFOLIO);
        var result = mvc.perform(post(endpoint+"/drafts").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                .contentType("application/json").content(terms)).andExpect(status().isOk()).andReturn();
        var review = json.readTree(result.getResponse().getContentAsString()).at("/data/review");
        var id = review.get("id").asString();
        var submit = post(endpoint+"/"+id+"/submit").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                .contentType("application/json").content("{\"review\":"+review+",\"confirmed\":true}");
        kis.reset();
        db.update("UPDATE live_trading_permissions SET locked=true WHERE user_id=?",owner);
        mvc.perform(submit).andExpect(status().isForbidden());
        assertTrue(kis.requests.isEmpty());
        db.update("UPDATE live_trading_permissions SET locked=false WHERE user_id=?",owner);
        quote("20",true);
        sellingPower();
        price();
        kis.reply("""
                {"rt_cd":"0","output":[{"mksc_shrn_iscd":"0001A0","bsop_date":"20261224",
                 "cntg_vi_hour":"100000","vi_cncl_hour":"000000","vi_cls_code":"Y"}]}
                """);
        mvc.perform(submit).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VI_ACTIVE"));
        assertTrue(kis.requests.getLast().contains("FHPST01390000"));
        assertFalse(kis.requests.stream().anyMatch(req -> req.startsWith("POST ")));
        mvc.perform(get("/api/accounts/"+account.id()+"/live-notifications").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].orderId").value(id))
                .andExpect(jsonPath("$.data[0].kind").value("REJECTION"));
    }

    @org.springframework.test.annotation.DirtiesContext // Isolate the cached trading calendar.
    @Test void expiredOrderWindowRequiresNewAuthenticationEvenWithFreshHttpTraffic() throws Exception {
        allowInstrument();
        var elapsed = new java.util.concurrent.atomic.AtomicLong();
        var stale = new AccountSession(owner,true,elapsed::get);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE,stale);
        var endpoint = "/api/accounts/"+account.id()+"/live-orders/drafts";
        var terms = """
                {"clientOrderId":"%s","tradingDay":"2026-12-24","kind":"LIMIT",
                 "symbol":"0001A0","side":"SELL","quantity":1,"limitPrice":70000}
                """.formatted(UUID.randomUUID());
        elapsed.set(Duration.ofMinutes(30).toNanos());
        mvc.perform(post(endpoint).session(session).header("X-CSRF-TOKEN",stale.csrfToken())
                .contentType("application/json").content(terms))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ORDER_LOCKED"));
        assertTrue(kis.requests.isEmpty());
        var fresh = new AccountSession(owner,true,elapsed::get);
        session.setAttribute(AccountSession.ATTRIBUTE,fresh);
        openDayAndPrice();
        kis.reply(PORTFOLIO);
        mvc.perform(post(endpoint).session(session).header("X-CSRF-TOKEN",fresh.csrfToken())
                .contentType("application/json").content(terms))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("DRAFT"));
        assertEquals(3,kis.requests.size());
    }

    @Test void statusUsesSessionAndExistingFeedWithoutRefreshingOrderActivity(
            @Autowired ExecutionFeedStatus feed) throws Exception {
        String path = "/api/trading/status";
        var session = new MockHttpSession();
        mvc.perform(get(path)).andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", "no-store"));
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, false));
        mvc.perform(get(path).session(session)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(Long.MAX_VALUE, true));
        mvc.perform(get(path).session(session).param("accountId", Long.toString(account.id())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reason").value("ACCOUNT_REQUIRED"))
                .andExpect(jsonPath("$.data.accountId").doesNotExist())
                .andExpect(jsonPath("$.data.accountConnected").value(false))
                .andExpect(jsonPath("$.data.orderEnabled").value(false));

        var ticker = new java.util.concurrent.atomic.AtomicLong();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, true, ticker::get));
        mvc.perform(get(path).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("LIVE"))
                .andExpect(jsonPath("$.data.accountConnected").value(true))
                .andExpect(jsonPath("$.data.reason").value("NO_PERMISSION"))
                .andExpect(jsonPath("$.data.orderEnabled").value(false))
                .andExpect(jsonPath("$.data.executionFeedConnected").value(false));
        allowInstrument();
        org.mockito.Mockito.when(feed.snapshot(owner, account.id())).thenReturn(
                new ExecutionFeedStatus.Snapshot(ExecutionFeedStatus.Phase.SUBSCRIBED,
                        ExecutionFeedStatus.Rest.INCOMPLETE, NOW));
        ticker.set(Duration.ofMinutes(29).toNanos());
        mvc.perform(get(path).session(session)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.accountId").value(account.id()))
                .andExpect(jsonPath("$.data.reason").value("READY"))
                .andExpect(jsonPath("$.data.orderEnabled").value(true))
                .andExpect(jsonPath("$.data.orderLocked").value(false))
                .andExpect(jsonPath("$.data.executionFeedConnected").value(true))
                .andExpect(jsonPath("$.data.executionFeed.phase").value("SUBSCRIBED"))
                .andExpect(jsonPath("$.data.executionFeed.reconciliation").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.executionFeed.lastNoticeAt").exists());
        ticker.set(Duration.ofMinutes(30).toNanos());
        mvc.perform(get(path).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason").value("ORDER_LOCKED"))
                .andExpect(jsonPath("$.data.orderLocked").value(true))
                .andExpect(jsonPath("$.data.orderEnabled").value(false));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void privateStatusChangeUsesNoInboxCursorAndNeverTurnsIntoAFill(
            @Autowired ExecutionFeedStatus feed) throws Exception {
        var http = new MockHttpSession();
        http.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, true));
        var subscribed = new ExecutionFeedStatus.Snapshot(ExecutionFeedStatus.Phase.SUBSCRIBED,
                ExecutionFeedStatus.Rest.INCOMPLETE, NOW);
        org.mockito.Mockito.when(feed.snapshot(owner,account.id())).thenReturn(
                ExecutionFeedStatus.Snapshot.IDLE, subscribed, subscribed);
        var stream = mvc.perform(get("/api/accounts/" + account.id() + "/live-notifications/stream")
                .session(http)).andExpect(request().asyncStarted()).andReturn();
        try {
            for (int n=0; n<100 && !stream.getResponse().getContentAsString().contains("SUBSCRIBED"); n++)
                Thread.sleep(50);
        } finally {
            http.invalidate();
            stream.getAsyncResult(5000);
        }
        var data = stream.getResponse().getContentAsString();
        assertTrue(data.indexOf("IDLE") >= 0 && data.indexOf("SUBSCRIBED") > data.indexOf("IDLE"));
        assertTrue(data.contains("INCOMPLETE"));
        assertEquals(2, data.lines().filter("event:execution-feed"::equals).count());
        assertFalse(data.contains("id:"));
        assertFalse(data.contains("live-notification"));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void statusSeparatesAccountAndInstrumentPermissionsWithoutBrokerRequests() throws Exception {
        String path = "/api/trading/status";
        var session = new MockHttpSession();
        var timer = new java.util.concurrent.atomic.AtomicLong();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, true, timer::get));
        String nxt = path + "?symbol=0001A0&venue=NXT";
        mvc.perform(get(nxt).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason").value("NO_PERMISSION"))
                .andExpect(jsonPath("$.data.instrument.permitted").value(false));
        allowInstrument();
        mvc.perform(get(path).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.instrument").doesNotHaveJsonPath());
        mvc.perform(get(path + "?symbol=0001A0&venue=KRX").session(session)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.instrument.symbol").value("0001A0"))
                .andExpect(jsonPath("$.data.instrument.venue").value("KRX"))
                .andExpect(jsonPath("$.data.instrument.permitted").value(true))
                .andExpect(jsonPath("$.data.instrument.maxQuantity").value(100));
        for (String denied : List.of(nxt, path + "?symbol=0001A0&venue=INTEGRATED", path + "?symbol=010140&venue=KRX")) {
            mvc.perform(get(denied).session(session)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.orderEnabled").value(true))
                    .andExpect(jsonPath("$.data.reason").value("READY"))
                    .andExpect(jsonPath("$.data.instrument.permitted").value(false))
                    .andExpect(jsonPath("$.data.instrument.maxQuantity").value(0));
        }
        db.update("UPDATE live_symbol_limits SET nxt_enabled=true WHERE user_id=?", owner);
        mvc.perform(get(nxt).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.instrument.venue").value("NXT"))
                .andExpect(jsonPath("$.data.instrument.permitted").value(true))
                .andExpect(jsonPath("$.data.instrument.maxQuantity").value(100));
        mvc.perform(get(nxt).sessionAttr(AccountSession.ATTRIBUTE, new AccountSession(Long.MAX_VALUE, true))
                        .param("accountId", Long.toString(account.id())))
                .andExpect(jsonPath("$.data.reason").value("ACCOUNT_REQUIRED"))
                .andExpect(jsonPath("$.data.instrument.permitted").value(false));
        timer.set(Duration.ofMinutes(30).toNanos());
        mvc.perform(get(nxt).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason").value("ORDER_LOCKED"))
                .andExpect(jsonPath("$.data.instrument.permitted").value(false))
                .andExpect(jsonPath("$.data.instrument.maxQuantity").value(0));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void referenceReadsOnlyLocalPermissionsAndSelectedBookWithoutOrderOrIdleRefresh() throws Exception {
        allowInstrument();
        var timer = new java.util.concurrent.atomic.AtomicLong();
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, true, timer::get));
        timer.set(Duration.ofMinutes(29).toNanos());
        String path = "/api/accounts/" + account.id() + "/limit-reference?symbol=0001A0&quantity=1";
        String query = path + "&side=BUY&venue=SESSION";
        mvc.perform(get(query)).andExpect(status().isUnauthorized());
        mvc.perform(get(query).session(session))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.data.reason").value("READY"))
                .andExpect(jsonPath("$.data.accountId").value(account.id()))
                .andExpect(jsonPath("$.data.venue").value("KRX"))
                .andExpect(jsonPath("$.data.limitPriceKrw").value(70100))
                .andExpect(jsonPath("$.data.quotedAt").value(NOW.toString()))
                .andExpect(jsonPath("$.data.expiresAt").value(NOW.plusSeconds(3).toString()));
        mvc.perform(get(path + "&side=SELL&venue=KRX").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.limitPriceKrw").value(70000));
        mvc.perform(get(path + "&side=BUY&venue=NXT").session(session))
                .andExpect(jsonPath("$.data.reason").value("OUTSIDE_SESSION"))
                .andExpect(jsonPath("$.data.limitPriceKrw").doesNotExist());
        mvc.perform(get(query.replace("0001A0","010140")).session(session))
                .andExpect(jsonPath("$.data.reason").value("NOT_PERMITTED"))
                .andExpect(jsonPath("$.data.limitPriceKrw").doesNotExist());
        mvc.perform(get(query.replace("quantity=1","quantity=101")).session(session))
                .andExpect(jsonPath("$.data.reason").value("QUANTITY_LIMIT"));
        mvc.perform(get(query.replace("/" + account.id() + "/", "/999999999/")).session(session))
                .andExpect(status().isNotFound());
        for (var invalid : List.of(query + "&quantity=2", query + "&side=SELL", query + "&venue=KRX",
                query.replace("SESSION","SOR"), query.replace("SESSION","INTEGRATED"),
                query.replace("quantity=1","quantity=0"), query.replace("0001A0",""), path)) {
            mvc.perform(get(invalid).session(session)).andExpect(status().isBadRequest());
        }
        timer.set(Duration.ofMinutes(30).toNanos());
        mvc.perform(get(query).session(session)).andExpect(jsonPath("$.data.reason").value("NOT_PERMITTED"))
                .andExpect(jsonPath("$.data.limitPriceKrw").doesNotExist());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM live_orders WHERE user_id=?", Integer.class, owner));
        assertTrue(kis.requests.isEmpty());
    }

    @Test
    @org.springframework.test.annotation.DirtiesContext
    void suggestedPriceCanOnlyCreateAReviewedLimitThroughExistingDraftChecks() throws Exception {
        allowInstrument();
        var login = new AccountSession(owner, true);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, login);
        String base = "/api/accounts/" + account.id();
        String query = base + "/limit-reference?symbol=0001A0&quantity=1&side=BUY&venue=KRX";
        var result = mvc.perform(get(query).session(session)).andExpect(status().isOk()).andReturn();
        var value = json.readTree(result.getResponse().getContentAsString()).get("data");
        assertTrue(kis.requests.isEmpty());
        var draft = new LiveOrderController.Terms(UUID.randomUUID(), LocalDate.parse(value.get("tradingDay").asString()),
                LiveOrderController.Kind.LIMIT, value.get("symbol").asString(), Side.valueOf(value.get("side").asString()),
                value.get("quantity").asLong(), value.get("limitPriceKrw").asLong(), null,
                MarketKey.Venue.valueOf(value.get("venue").asString()));
        var request = post(base + "/live-orders/drafts").session(session).header("X-CSRF-TOKEN",login.csrfToken())
                .contentType("application/json").content(json.writeValueAsString(draft));
        db.update("UPDATE live_trading_permissions SET locked=true WHERE user_id=?",owner);
        mvc.perform(request).andExpect(status().isForbidden());
        assertTrue(kis.requests.isEmpty());
        db.update("UPDATE live_trading_permissions SET locked=false WHERE user_id=?",owner);
        openDayAndPrice();
        kis.reply(PORTFOLIO);
        mvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("DRAFT"))
                .andExpect(jsonPath("$.data.review.terms.venue").value("KRX"))
                .andExpect(jsonPath("$.data.review.terms.limitPrice").value(70100));
        assertFalse(kis.requests.stream().anyMatch(call -> call.startsWith("POST ")));
    }

    @Test void instrumentStatusRejectsPartialInvalidAndAmbiguousSelections() throws Exception {
        for (String query : List.of("symbol=010140", "venue=NXT", "symbol=&venue=NXT", "symbol=010140&venue=",
                "symbol=01014&venue=KRX", "symbol=010140&venue=ALL", "symbol=010140&venue=NXT&venue=KRX",
                "symbol=010140&symbol=0001A0&venue=KRX")) {
            mvc.perform(get("/api/trading/status?" + query)
                            .sessionAttr(AccountSession.ATTRIBUTE, new AccountSession(owner, true)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
        assertTrue(kis.requests.isEmpty());
    }

    @Test void tradingStatusNeverSelectsTheFirstOfMultipleAccounts() throws Exception {
        allowInstrument();
        kis.reply(MockKisConfig.TOKEN);
        kis.reply(MockKisConfig.EMPTY);
        accounts.connect(owner, new KisCredentials("REAL", "other-key", "other-secret", "00123457", "01", "demo-user"));
        kis.reset();
        mvc.perform(get("/api/trading/status").sessionAttr(AccountSession.ATTRIBUTE, new AccountSession(owner, true)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reason").value("MULTIPLE_ACCOUNTS"))
                .andExpect(jsonPath("$.data.accountId").doesNotExist())
                .andExpect(jsonPath("$.data.orderEnabled").value(false));
        assertTrue(kis.requests.isEmpty());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"KRX,10:00,BUY", "KRX,10:00,SELL", "NXT,17:00,BUY", "NXT,17:00,SELL"})
    void oneShareVoiceIntentStopsAtReview(MarketKey.Venue venue, LocalTime time, Side side,
                                           @Autowired KrxSessions schedule) throws Exception {
        var day = LocalDate.of(2026, 12, 30);
        var clock = Clock.fixed(day.atTime(time).atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneOffset.UTC);
        var key = new MarketKey("010140", venue, day);
        var login = new AccountSession(owner, true);
        var request = new MockHttpServletRequest("POST", "/");
        request.getSession().setAttribute(AccountSession.ATTRIBUTE, login);
        request.setAttribute(AccountSession.ATTRIBUTE, login);
        journal.setBuyLimits(owner, day, 20000, 20000, 1, false);
        db.update("INSERT INTO live_trading_permissions VALUES (?,?,?,false)", owner, account.id(), day);
        db.update("INSERT INTO live_symbol_limits(user_id, account_id, trading_day, symbol, max_quantity, nxt_enabled) VALUES (?,?,?,?,1,?)",
                owner, account.id(), day, key.symbol(), venue == MarketKey.Venue.NXT);
        addedStock = db.queryForList("""
                INSERT INTO stocks(market,symbol,isin,name,stock_type)
                VALUES ('KOSPI','010140','KR0000000000','삼성중공업','COMMON') ON CONFLICT DO NOTHING RETURNING id
                """, Long.class).stream().findFirst().orElse(null);
        var health = new LiveMarketHealth() {
            public boolean eligible(long user, MarketKey market) { return false; }
            public Optional<com.stock.api.market.stream.MarketEvent.Book> selectedBook(AccountSession member, MarketKey market) {
                return member == login && market.equals(key)
                        ? Optional.of(LimitReferenceControllerTest.book(key, clock.instant(), 15860, 15850))
                        : Optional.empty();
            }
        };
        try (var channels = kis.channels(resolver, vault, tokens, json, clock)) {
            var server = new LiveOrderController.Server(new LiveTradingRules(db, clock), clock, Duration.ofSeconds(3), channels);
            var market = new KrxOrderMarket(new KisQuoteSource(quotes, schedule), schedule, Optional.of(health));
            var live = new TradingStatusController.Live(server, resolver, Optional.empty());
            var refs = new LimitReferenceController(live, market);
            var ref = refs.reference(account.id(), key.symbol(), side.name(), "SESSION", "1", login).data();
            assertEquals(LimitReferenceController.Reason.READY, ref.reason());
            assertEquals(venue, ref.venue());
            assertEquals(1, ref.quantity());
            assertEquals(side == Side.BUY ? 15860L : 15850L, ref.limitPriceKrw());
            assertEquals(LimitReferenceController.Reason.QUANTITY_LIMIT,
                    refs.reference(account.id(), key.symbol(), side.name(), "SESSION", "2", login).data().reason());
            assertEquals(LimitReferenceController.Reason.NOT_PERMITTED,
                    refs.reference(account.id(), "005930", side.name(), "SESSION", "1", login).data().reason());
            assertTrue(kis.requests.isEmpty());
            kis.reply("""
                    {"rt_cd":"0","output":[{"bass_dt":"20261230","opnd_yn":"Y"}]}
                    """);
            kis.reply("""
                    {"rt_cd":"0","output":{"stck_shrn_iscd":"010140","stck_prpr":"15850","stck_oprc":"15700",
                    "stck_hgpr":"15900","stck_lwpr":"15500","acml_vol":"32","temp_stop_yn":"N",
                    "stck_mxpr":"20000","stck_llam":"10000"}}
                    """);
            kis.reply(PORTFOLIO.replace("0001A0", "010140"));
            var terms = new LiveOrderController.Terms(UUID.randomUUID(), ref.tradingDay(), LiveOrderController.Kind.LIMIT,
                    ref.symbol(), ref.side(), ref.quantity(), ref.limitPriceKrw(), null, ref.venue());
            var controller = new LiveOrderController(server, market, resolver, journal, database, reads);
            var result = controller.draft(request, account.id(), terms).data();
            assertEquals(State.DRAFT, result.state());
            assertEquals(terms, result.review().terms());
            assertTrue(kis.requests.stream().noneMatch(s -> s.startsWith("POST ")));
        }
    }

    @Test void oneWonDraftIsRejectedWithoutBrokerReads() throws Exception {
        allowInstrument();
        var member = new AccountSession(owner,true);
        var http = new MockHttpSession();
        http.setAttribute(AccountSession.ATTRIBUTE, member);
        var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.LIMIT,
                order.symbol(), Side.BUY, 1, 1L, null);
        mvc.perform(post("/api/accounts/" + account.id() + "/live-orders/drafts")
                .session(http).header("X-CSRF-TOKEN", member.csrfToken())
                .contentType("application/json").content(json.writeValueAsBytes(terms)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("KRX_LIMIT"));
        assertTrue(kis.requests.isEmpty());
        assertTrue(journal.find(owner, new Key(account, terms.clientOrderId())).isEmpty());
    }

    @Test void encryptedNoticeThenRestReconnectAndDuplicateProduceOneSsePerCumulativeFill() throws Exception {
        var draft = service.draft(order);
        capacity(11,10);
        service.submit(draft.id(), order, true);
        var partial = page("00012",3).replace("\"rmn_qty\"", "\"tot_ccld_amt\":\"207001\",\"rmn_qty\"")
                .replace("cnc_cfrm_qty","cncl_cfrm_qty").replace("\"cncl_yn\":\"N\"", "\"cncl_yn\":\"\"");
        kis.reply(200,partial,"D");
        EncryptedNoticeFixture.deliver(session(owner), fixed, notice(), "N");
        var first = inbox.list(owner, account).getFirst();
        assertEquals(3L, first.cumulative());
        assertEquals(7L, first.remainingQuantity());
        assertEquals(Side.BUY, first.side());
        assertEquals("69000.3333", first.averageFillPriceKrw().toPlainString());
        assertEquals(draft.id(), first.orderId());
        var full = page("00012",10).replace("\"rmn_qty\"", "\"tot_ccld_amt\":\"690010.00\",\"rmn_qty\"")
                .replace("cnc_cfrm_qty","cncl_cfrm_qty").replace("\"cncl_yn\":\"N\"", "\"cncl_yn\":\"\"");
        try (var recovered = session(owner)) {
            kis.reply(200,full,"D");
            recovered.refresh();
        }
        kis.reply(200,full,"D");
        EncryptedNoticeFixture.deliver(session(owner), fixed, notice(), "N");
        assertEquals(State.FILLED, journal.find(owner,draft.id()).orElseThrow().state());
        assertEquals(List.of(10L,3L),inbox.list(owner,account).stream().map(JdbcLiveInbox.Notice::cumulative).toList());
        assertEquals(1,sent);
        var http = new MockHttpSession();
        http.setAttribute(AccountSession.ATTRIBUTE,new AccountSession(owner,true));
        var stream = mvc.perform(get("/api/accounts/" + account.id() + "/live-notifications/stream")
                .session(http).header("Last-Event-ID", first.id()).param("after", "0"))
                .andExpect(request().asyncStarted()).andReturn();
        for (int i = 0; i < 100 && !stream.getResponse().getContentAsString().contains("\"cumulative\":10"); i++)
            Thread.sleep(50);
        http.invalidate();
        stream.getAsyncResult(5000);
        String events = stream.getResponse().getContentAsString();
        assertEquals(first, inbox.list(owner, account).getLast());
        assertTrue(events.contains("\"averageFillPriceKrw\":69001"));
        assertTrue(events.contains("\"remainingQuantity\":0"));
        assertTrue(events.contains("\"side\":\"BUY\""));
        assertEquals(1, events.lines().filter("event:live-notification"::equals).count());
        assertTrue(events.contains("\"orderId\":\"" + draft.id() + "\""));
        assertTrue(events.contains("\"cumulative\":10"));
        assertFalse(events.contains("\"cumulative\":3"));
    }

    @Test void encryptedMarketExecutionReconcilesRestAndPersistsPartialFill() throws Exception {
        try (var channels = kis.channels(resolver,vault,tokens,json,fixed)) {
            var actions = actions(channels);
            var command = new KisOrder.Cash(nextKey(),DAY,order.symbol(),Side.BUY,KisOrder.Market.INSTANCE,10);
            var review = actions.draft(command).review();
            kis.reply("""
                    {"rt_cd":"0","output":{"nrcvb_buy_amt":"900000","nrcvb_buy_qty":"10"}}
                    """);
            accepted(7);
            assertEquals(State.OPEN,actions.submit(review,true).state());
            kis.reply(200,page("00012",3),"D");
            EncryptedNoticeFixture.deliver(session(owner),fixed,notice());
            assertEquals(State.PARTIALLY_FILLED,actions.find(review.id()).state());
            assertEquals(7L, db.queryForObject("SELECT remaining FROM live_executions WHERE order_id=?",
                    Long.class,review.id()));
            assertEquals(1,alerts.size());
            assertEquals(1,inbox.list(owner,account).size());
        }
    }

    @Test void replacementDoesNotResendAnInterruptedPostWithoutReceipt(
            @Autowired org.springframework.context.ApplicationContext context) {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft, NOW));
        var target = new LiveExecutionRecovery.Target(owner, account.id(), DAY);
        var replacement = new JdbcLiveOrderJournal(database);
        try (var worker = context.getAutowireCapableBeanFactory().createBean(LiveExecutionRecovery.class)) {
            assertFalse(worker.reconcile(target));
            assertEquals(State.SUBMITTING, replacement.find(owner, draft.id()).orElseThrow().state());
            assertFalse(replacement.claim(draft, NOW));
            db.update("UPDATE live_orders SET created_at=? WHERE id=?", java.sql.Timestamp.from(NOW.minusSeconds(361)), draft.id());
            assertFalse(worker.reconcile(target));
            var unknown = replacement.find(owner, draft.id()).orElseThrow();
            assertEquals(State.UNKNOWN, unknown.state());
            assertNull(unknown.brokerOrderNo());
            assertFalse(replacement.claim(unknown.draft(), NOW));
            assertFalse(recovery.reconcile(target));
            assertEquals(1300000, replacement.buyLimits(owner,
                    new MarketKey(order.symbol(), MarketKey.Venue.KRX, DAY)).dailyRemaining());
        }
        assertTrue(kis.requests.isEmpty());
        assertTrue(inbox.list(owner, account).isEmpty());
        assertEquals(0, sent);
    }

    @Test void replacementResumesFromReceiptAndLateNoticeDoesNotDuplicateRestFill(
            @Autowired org.springframework.context.ApplicationContext context) throws Exception {
        var draft = service.draft(order);
        capacity(11, 10);
        service.submit(draft.id(), order, true);
        kis.reset();
        var target = new LiveExecutionRecovery.Target(owner, account.id(), DAY);
        try (var worker = context.getAutowireCapableBeanFactory().createBean(LiveExecutionRecovery.class)) {
            kis.reply(503, "{}", "");
            assertFalse(worker.reconcile(target));
            assertEquals(State.OPEN, journal.find(owner, draft.id()).orElseThrow().state());
            assertFalse(new JdbcLiveOrderJournal(database).claim(draft, NOW));
            kis.reply(200, page("00012", 3), "D");
            assertTrue(worker.reconcile(target));
            kis.reply(200, page("00012", 3), "D");
            EncryptedNoticeFixture.deliver(session(owner), fixed, notice(), "N");
            kis.reply(200, page("00012", 10), "D");
            assertTrue(worker.reconcile(target));
        }
        assertEquals(State.FILLED, journal.find(owner, draft.id()).orElseThrow().state());
        assertEquals(List.of(10L, 3L), inbox.list(owner, account).stream().map(JdbcLiveInbox.Notice::cumulative).toList());
        assertEquals(4, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
        assertEquals(1, sent);
    }

    @Test void twoWorkersSharingPostgresPerformOneLookupAndReleaseOnFailure(
            @Autowired org.springframework.context.ApplicationContext context) throws Exception {
        var draft = service.draft(order);
        capacity(11,10);
        service.submit(draft.id(), order, true);
        kis.reset();
        var target = new LiveExecutionRecovery.Target(owner,account.id(),DAY);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        kis.reply(() -> {
            entered.countDown();
            try {
                if (!resume.await(5, java.util.concurrent.TimeUnit.SECONDS)) return "{}";
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return "{}";
            }
            return page("00012",3);
        }, "D");
        try (var rival = context.getAutowireCapableBeanFactory().createBean(LiveExecutionRecovery.class);
             var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = worker.submit(() -> recovery.reconcile(target));
            try {
                assertTrue(entered.await(4, java.util.concurrent.TimeUnit.SECONDS));
                assertFalse(rival.reconcile(target));
            } finally {
                resume.countDown();
            }
            assertTrue(first.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1,kis.requests.size());
            assertEquals(1,inbox.list(owner, account).size());
            kis.reply(503,"{}","");
            assertFalse(rival.reconcile(target));
            kis.reply(200,page("00012",10),"D");
            assertTrue(recovery.reconcile(target));
        }
        assertEquals(State.FILLED, journal.find(owner,draft.id()).orElseThrow().state());
        assertEquals(1,sent);
    }

    @Test void staggeredSchedulesShareCadenceAndOnlyTheOwnerCanRenewOrRelease() {
        var scope = new Scope(account, DAY);
        var prior = new Scope(account, DAY.minusDays(1));
        var scan = RecoveryLease.Trigger.SCAN;
        var audit = RecoveryLease.Trigger.AUDIT;
        try (var active = RecoveryLease.acquire(database, scope, scan);
             var independent = RecoveryLease.acquire(database, prior, audit)) {
            assertThrows(RecoveryLease.Busy.class, () -> RecoveryLease.acquire(database, scope, audit));
            assertThrows(IllegalStateException.class, () -> active.check(prior));
            independent.check(prior);
            active.check(scope);
        }
        assertThrows(RecoveryLease.Busy.class, () -> RecoveryLease.acquire(database, scope, scan));
        // A feed-connected scan may not have called REST. A full audit is still due.
        try (var full = RecoveryLease.acquire(database, scope, audit)) { full.check(scope); }
        assertThrows(RecoveryLease.Busy.class, () -> RecoveryLease.acquire(database, scope, audit));
        db.update("""
                UPDATE live_reconciliation_leases SET last_scan=now()-interval '5 seconds'
                WHERE account_id=? AND trading_day=?
                """, account.id(), DAY);
        try (var next = RecoveryLease.acquire(database, scope, scan)) { next.check(scope); }
    }

    @Test void lateBrokerResponseCannotApplyOrReleaseASuccessorsLease() throws Exception {
        var draft = service.draft(order);
        capacity(11,10);
        service.submit(draft.id(), order, true);
        var scope = new Scope(account, DAY);
        var successor = new java.util.concurrent.atomic.AtomicReference<RecoveryLease>();
        kis.reset();
        kis.reply(() -> {
            db.update("""
                    UPDATE live_reconciliation_leases SET expires_at=now()-interval '1 second'
                    WHERE account_id=? AND trading_day=?
                    """, account.id(), DAY);
            successor.set(RecoveryLease.acquire(database, scope, RecoveryLease.Trigger.DIRECT));
            return page("00012",10);
        }, "D");
        try (var stream = session(owner)) {
            var failure = assertThrows(IllegalStateException.class, stream::refresh);
            assertEquals("Reconciliation lease lost", failure.getMessage());
        } finally {
            try (var current = successor.get()) {
                assertNotNull(current);
                current.check(scope);
            }
        }
        assertEquals(State.OPEN, journal.find(owner,draft.id()).orElseThrow().state());
        assertTrue(inbox.list(owner, account).isEmpty());
        kis.reply(200,page("00012",10),"D");
        assertTrue(recovery.reconcile(new LiveExecutionRecovery.Target(owner,account.id(),DAY)));
        assertEquals(1,inbox.list(owner, account).size());
        assertEquals(1,sent);
    }

    @Test void contentionKeepsPrivateNoticeAndPreventsConcurrentManualAndAutomaticReads() throws Exception {
        var draft = service.draft(order);
        assertTrue(journal.claim(draft, NOW));
        failOpenAfterReceipt(draft.id());
        kis.reset();
        var scope = new Scope(account, DAY);
        try (var active = RecoveryLease.acquire(database, scope, RecoveryLease.Trigger.AUDIT);
             var stream = session(owner)) {
            recover(draft.id()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORDER_UNAVAILABLE"));
            assertFalse(recovery.reconcile(new LiveExecutionRecovery.Target(owner, account.id(), DAY)));
            assertThrows(RecoveryLease.Busy.class, stream::refresh);
            assertEquals(1, stream.onNotice(notice()).missing().size());
            assertEquals(1, noticeCount(draft.id()));
            assertTrue(kis.requests.isEmpty());
        }
        kis.reply(200,page("00012",3),"D");
        recover(draft.id()).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("PARTIALLY_FILLED"));
        assertEquals(1,kis.requests.size());
        assertEquals(1,inbox.list(owner,account).size());
        assertEquals(0,sent);
    }

    @Test void noticeForConfirmedOrderIsStoredBeforeCompetingRefreshIsDeferred() throws Exception {
        var draft = service.draft(order);
        capacity(11,10);
        service.submit(draft.id(), order, true);
        kis.reset();
        try (var active = RecoveryLease.acquire(database, new Scope(account, DAY), RecoveryLease.Trigger.SCAN);
             var stream = session(owner)) {
            assertThrows(RecoveryLease.Busy.class, () -> stream.onNotice(notice()));
            assertEquals(1, noticeCount(draft.id()));
            assertTrue(kis.requests.isEmpty());
        }
        kis.reply(200,page("00012",3),"D");
        try (var stream = session(owner)) { assertTrue(stream.refresh().complete()); }
        assertEquals(1,inbox.list(owner,account).size());
        assertEquals(1,sent);
    }

    @Test void offlinePrivateFeedRecoversWithoutChartAndReplaysExactlyOneFillToSse() throws Exception {
        var draft = service.draft(order);
        capacity(11,10);
        service.submit(draft.id(),order,true);
        kis.reply(200,"{\"rt_cd\":\"0\",\"output1\":[]}","D");
        assertFalse(recovery.reconcile(new LiveExecutionRecovery.Target(owner,account.id(),DAY)));
        assertEquals(State.OPEN,journal.find(owner,draft.id()).orElseThrow().state());
        assertTrue(inbox.list(owner, account).isEmpty());
        assertFalse(recovery.reconcile(new LiveExecutionRecovery.Target(owner+1000,account.id(),DAY)));
        assertFalse(recovery.reconcile(new LiveExecutionRecovery.Target(owner,account.id(),DAY.minusDays(1))));
        kis.reply(200,page("00012",10),"D");
        recovery.scan();
        for (int i=0; i<100 && inbox.list(owner,account).isEmpty(); i++) Thread.sleep(50);
        assertEquals(State.FILLED,journal.find(owner,draft.id()).orElseThrow().state());
        assertEquals(1,inbox.list(owner,account).size());
        // A delayed private notice must not add a second fill or repeat a submission.
        kis.reply(200,page("00012",10),"D");
        EncryptedNoticeFixture.deliver(session(owner),fixed,notice(),"N");
        assertEquals(1,inbox.list(owner,account).size());
        var http=new MockHttpSession();
        http.setAttribute(AccountSession.ATTRIBUTE,new AccountSession(owner,true));
        var stream=mvc.perform(get("/api/accounts/"+account.id()+"/live-notifications/stream")
                .session(http)).andExpect(request().asyncStarted()).andReturn();
        try {
            for(int i=0; i<100 && !stream.getResponse().getContentAsString().contains("cumulative"); i++)
                Thread.sleep(50);
            assertTrue(lease.member.valid());
            assertEquals(owner,lease.member.userId());
            assertTrue(lease.member.permits(account.id()));
            assertFalse(lease.member.permits(account.id()+1));
            String data=stream.getResponse().getContentAsString();
            assertEquals(1,data.lines().filter("event:live-notification"::equals).count());
            assertTrue(data.contains(draft.id().toString()));
            assertTrue(data.contains("\"cumulative\":10"));
        } finally {
            http.invalidate();
            stream.getAsyncResult(5000);
        }
        assertTrue(lease.released);
        assertFalse(lease.member.valid());
        assertEquals(1,sent);
    }

    @Test void restReconciliationRejectsStaleRowsAndNeverRollsPartialFillBack() {
        var draft=service.draft(order);
        capacity(11,10);
        service.submit(draft.id(),order,true);
        kis.reply(200,page("00012",3),"D");
        assertTrue(recovery.reconcile(new LiveExecutionRecovery.Target(owner,account.id(),DAY)));
        kis.reply(200,page("00012",1),"D");
        assertFalse(recovery.reconcile(new LiveExecutionRecovery.Target(owner,account.id(),DAY)));
        assertEquals(State.PARTIALLY_FILLED,journal.find(owner,draft.id()).orElseThrow().state());
        assertEquals(List.of(3L),inbox.list(owner,account).stream().map(JdbcLiveInbox.Notice::cumulative).toList());
        kis.reply(503,"{}","");
        assertFalse(recovery.reconcile(new LiveExecutionRecovery.Target(owner,account.id(),DAY)));
        assertEquals(1,sent);
    }

    @org.springframework.test.annotation.DirtiesContext
    @Test void limitSubmitRejectsActiveFailedAndIncompleteViBeforeBrokerDispatch() throws Exception {
        allowInstrument();
        var member = new AccountSession(owner, true);
        var http = new MockHttpSession();
        http.setAttribute(AccountSession.ATTRIBUTE, member);
        String base = "/api/accounts/" + account.id() + "/live-orders";
        openDayAndPrice();
        kis.reply(PORTFOLIO);
        var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.LIMIT,
                order.symbol(), Side.SELL, 1, 70000L, null);
        var draft = mvc.perform(post(base + "/drafts").session(http).header("X-CSRF-TOKEN",member.csrfToken())
                .contentType("application/json").content(json.writeValueAsBytes(terms)))
                .andExpect(status().isOk()).andReturn();
        var review = json.readTree(draft.getResponse().getContentAsString()).at("/data/review");
        var id = UUID.fromString(review.path("id").asString());
        record Scenario(int httpCode, String body, String page, String error) {}
        for (var sample : List.of(
                new Scenario(200, """
                        {"rt_cd":"0","output":[{"mksc_shrn_iscd":"0001A0","bsop_date":"20261224",
                        "cntg_vi_hour":"093000","vi_cncl_hour":"000000","vi_cls_code":"Y"}]}
                        """, "", "VI_ACTIVE"),
                new Scenario(503, "{}", "", "VI_UNCONFIRMED"),
                new Scenario(200, "{\"rt_cd\":\"0\",\"output\":[]}", "M", "VI_UNCONFIRMED"),
                new Scenario(200, "{\"rt_cd\":\"1\",\"output\":[]}", "", "VI_UNCONFIRMED"))) {
            price();
            kis.reply(sample.httpCode(), sample.body(), sample.page());
            mvc.perform(post(base + "/" + id + "/submit").session(http).header("X-CSRF-TOKEN",member.csrfToken())
                    .contentType("application/json").content("{\"review\":" + review + ",\"confirmed\":true}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(sample.error()));
            assertEquals(State.DRAFT, journal.find(owner,id).orElseThrow().state());
            assertTrue(kis.requests.getLast().contains("FHPST01390000"));
            assertTrue(kis.requests.stream().noneMatch(r -> r.startsWith("POST")));
        }
    }

    @org.springframework.test.annotation.DirtiesContext
    @Test void drainDuringBrokerResponsePersistsReceiptAndBlocksNextSubmit(
            @Autowired org.springframework.context.ApplicationContext context) throws Exception {
        allowInstrument();
        var member = new AccountSession(owner, true);
        var http = new MockHttpSession();
        http.setAttribute(AccountSession.ATTRIBUTE, member);
        String base = "/api/accounts/" + account.id() + "/live-orders";
        openDayAndPrice();
        kis.reply(PORTFOLIO);
        var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.LIMIT,
                order.symbol(), Side.SELL, 1, 70000L, null);
        var draft = mvc.perform(post(base + "/drafts").session(http).header("X-CSRF-TOKEN", member.csrfToken())
                .contentType("application/json").content(json.writeValueAsBytes(terms)))
                .andExpect(status().isOk()).andReturn();
        var review = json.readTree(draft.getResponse().getContentAsString()).at("/data/review");
        var id = UUID.fromString(review.path("id").asString());
        var submit = post(base + "/" + id + "/submit").session(http).header("X-CSRF-TOKEN", member.csrfToken())
                .contentType("application/json").content("{\"review\":" + review + ",\"confirmed\":true}");
        quote("20");
        sellingPower();
        kis.reply(() -> {
            AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
            return """
                    {"rt_cd":"0","msg_cd":"OK","output":{"KRX_FWDG_ORD_ORGNO":"00012","ODNO":"0000000007"}}
                    """;
        });
        try {
            mvc.perform(submit).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("OPEN"));
            assertEquals("0000000007", journal.find(owner, id).orElseThrow().brokerOrderNo());
            mvc.perform(submit).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("ORDER_DRAINING"));
            mvc.perform(get(base + "/" + id).session(http)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.state").value("OPEN"));
            assertEquals(1, kis.requests.stream().filter(r -> r.contains("TTTC0011U")).count());
        } finally {
            AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
        }
    }

    @org.springframework.test.annotation.DirtiesContext
    @Test void oneShareSellBlockedThenNewReviewAndRestFillWithoutPrivateSocket() throws Exception {
        allowInstrument();
        var member=new AccountSession(owner,true);
        var http=new MockHttpSession();
        http.setAttribute(AccountSession.ATTRIBUTE,member);
        String base="/api/accounts/"+account.id()+"/live-orders";
        openDayAndPrice();
        for (int attempt=0; attempt<2; attempt++) {
            if (attempt==1) price();
            kis.reply(PORTFOLIO);
            var terms=new LiveOrderController.Terms(UUID.randomUUID(),DAY,LiveOrderController.Kind.LIMIT,
                    order.symbol(),Side.SELL,1,70000L,null);
            var draft=mvc.perform(post(base+"/drafts").session(http).header("X-CSRF-TOKEN",member.csrfToken())
                    .contentType("application/json").content(json.writeValueAsBytes(terms)))
                    .andExpect(status().isOk()).andReturn();
            var review=json.readTree(draft.getResponse().getContentAsString()).at("/data/review");
            var id=UUID.fromString(review.path("id").asString());
            var submit=post(base+"/"+id+"/submit").session(http).header("X-CSRF-TOKEN",member.csrfToken())
                    .contentType("application/json").content("{\"review\":"+review+",\"confirmed\":true}");
            quote("20");
            if (attempt==0) {
                kis.reply("""
                        {"rt_cd":"0","output":{"pdno":"0001A0","ord_psbl_qty":"0"}}
                        """);
                mvc.perform(submit).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("ORDER_UNAVAILABLE"))
                        .andExpect(jsonPath("$.reason").value("INSUFFICIENT_SELLABLE"));
                var blocked=journal.find(owner,id).orElseThrow();
                assertEquals("BLOCKED",blocked.rejectionCode());
                assertNull(blocked.brokerOrderNo());
                assertTrue(kis.requests.stream().noneMatch(r->r.startsWith("POST ")));
                continue;
            }
            sellingPower();
            accepted(7);
            mvc.perform(submit).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("OPEN"));
            kis.reply(200, """
                    {"rt_cd":"0","ctx_area_fk100":"","ctx_area_nk100":"","output1":[
                     {"ord_dt":"20261224","ord_gno_brno":"00012","odno":"0000000007","orgn_odno":"0000000000",
                      "pdno":"0001A0","sll_buy_dvsn_cd":"01","ord_qty":"1","tot_ccld_qty":"1",
                      "rmn_qty":"0","rjct_qty":"0","cncl_cfrm_qty":"0","cncl_yn":""}]}
                    ""","D");
            recovery.scan();
            for(int i=0; i<100 && journal.find(owner,id).orElseThrow().state()!=State.FILLED; i++)
                Thread.sleep(50);
            mvc.perform(get(base+"/"+id).session(http)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.state").value("FILLED"));
            mvc.perform(submit).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.reason").value("ORDER_STATE_CHANGED"));
            assertEquals(1,kis.requests.stream().filter(r->r.contains("TTTC0011U")).count());
            assertEquals(1,inbox.list(owner,account).stream().filter(row->id.equals(row.orderId())
                    && row.cumulative()==1).count());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(Side.class)
    void nxtLimitBindsVenueFromReviewToRestAndOneFill(Side side) throws Exception {
        allowInstrument();
        var request = new MockHttpServletRequest("POST", "/");
        var login = new AccountSession(owner, true);
        request.getSession().setAttribute(AccountSession.ATTRIBUTE, login);
        request.setAttribute(AccountSession.ATTRIBUTE, login);
        var clock = Clock.fixed(Instant.parse("2026-12-24T08:00:00Z"), ZoneOffset.UTC);
        var schedule = new KrxSessions(Map.of(DAY,
                new KrxSessions.Hours(LocalTime.of(9, 0), LocalTime.of(15, 30))));
        var health = new LiveMarketHealth() {
            public boolean eligible(long user, MarketKey key) { return false; }
            public ManualStatus manualLimit(long user, MarketKey key) {
                assertEquals(owner, user);
                assertEquals(new MarketKey(order.symbol(), MarketKey.Venue.NXT, DAY), key);
                return ManualStatus.BOOK_STALE;
            }
        };
        try (var channels = kis.channels(resolver, vault, tokens, json, clock)) {
            var server = new LiveOrderController.Server(new LiveTradingRules(db, clock), clock, Duration.ofSeconds(3), channels);
            var market = new KrxOrderMarket(new KisQuoteSource(quotes, schedule), schedule, Optional.of(health));
            var controller = new LiveOrderController(server, market, resolver, journal, database, reads);
            var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.LIMIT,
                    order.symbol(), side, 1, 70000L, null, MarketKey.Venue.NXT);
            var krx = new LiveOrderController.Terms(terms.clientOrderId(), DAY, terms.kind(), order.symbol(),
                    side, 1, 70000L, null);
            assertThrows(IllegalStateException.class, () -> controller.draft(request, account.id(), terms));
            assertTrue(kis.requests.isEmpty());
            db.update("UPDATE live_symbol_limits SET nxt_enabled=true WHERE user_id=?", owner);
            openDayAndPrice();
            kis.reply(PORTFOLIO);
            var review = controller.draft(request, account.id(), terms).data().review();
            assertEquals(terms, review.terms());
            assertEquals(terms, json.readValue(json.writeValueAsBytes(review), LiveOrderController.Review.class).terms());
            assertEquals(MarketKey.Venue.NXT, journal.find(owner, review.id()).orElseThrow().draft().order().venue());
            assertTrue(kis.requests.stream().anyMatch(r -> r.contains("FID_COND_MRKT_DIV_CODE=NX")));
            kis.reset();
            var confirmation = new LiveOrderController.Confirmation(review, true);
            var changed = new LiveOrderController.Review(review.id(), account.id(), krx, review.riskPrice(),
                    review.expiresAt(), review.estimatedPrice(), review.expectedAmount(), review.projectedWeightPercent());
            assertThrows(IllegalStateException.class, () -> controller.draft(request, account.id(), krx));
            assertThrows(IllegalStateException.class, () -> controller.submit(request, account.id(), review.id(),
                    new LiveOrderController.Confirmation(changed, true)));
            request.addHeader("X-Order-Venue", "KRX");
            assertThrows(IllegalStateException.class, () -> controller.submit(request, account.id(), review.id(), confirmation));
            request.removeHeader("X-Order-Venue");
            assertTrue(kis.requests.isEmpty());

            price();
            sessionReply("20", clock);
            if (side == Side.BUY) {
                for (int unit : new int[]{90000,70000}) {
                    kis.reply("""
                            {"rt_cd":"0","output":{"nrcvb_buy_amt":"80000","ord_psbl_cash":"80000",
                            "nrcvb_buy_qty":"%d","psbl_qty_calc_unpr":"%d"}}
                            """.formatted(unit == 90000 ? 0 : 1, unit));
                }
            } else sellingPower();
            accepted(7);
            assertEquals(State.OPEN, controller.submit(request, account.id(), review.id(), confirmation).data().state());
            assertThrows(IllegalStateException.class, () -> controller.submit(request, account.id(), review.id(), confirmation));
            var cancel = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.CANCEL,
                    terms.symbol(), side, 1, null, terms.clientOrderId());
            assertThrows(IllegalStateException.class, () -> controller.draft(request, account.id(), cancel));
            var posts = kis.requests.stream().filter(r -> r.startsWith("POST")).toList();
            assertEquals(1, posts.size());
            assertTrue(posts.getFirst().contains(side == Side.BUY ? "TTTC0012U" : "TTTC0011U"));
            assertTrue(posts.getFirst().contains("\"EXCG_ID_DVSN_CD\":\"NXT\""));
            assertTrue(posts.getFirst().contains("\"ORD_DVSN\":\"00\""));

            String row = """
                    {"rt_cd":"0","ctx_area_fk100":"","ctx_area_nk100":"","output1":[
                     {"ord_dt":"20261224","ord_gno_brno":"00012","odno":"0000000007","orgn_odno":"0000000000",
                      "pdno":"0001A0","sll_buy_dvsn_cd":"%s","ord_qty":"1","tot_ccld_qty":"1",
                      "rmn_qty":"0","rjct_qty":"0","cncl_cfrm_qty":"0","cncl_yn":"","excg_id_dvsn_cd":"NXT"}]}
                    """.formatted(side == Side.BUY ? "02" : "01");
            try (var session = session(owner)) {
                for (var other : List.of(row.replace("NXT","KRX"), row.replace(",\"excg_id_dvsn_cd\":\"NXT\"",""))) {
                    kis.reply(200, other, "D");
                    assertThrows(IllegalStateException.class, session::refresh);
                    assertEquals(State.OPEN, journal.find(owner, review.id()).orElseThrow().state());
                    assertTrue(inbox.list(owner, account).isEmpty());
                }
                kis.reply(200, row, "D");
                var fields = notice().split("\\^", -1);
                fields[4] = side == Side.BUY ? "02" : "01";
                fields[9] = fields[16] = "1";
                fields[10] = "70000";
                fields[11] = "170001";
                assertTrue(session.onNotice(String.join("^", fields)).complete());
                kis.reply(200, row, "D");
                assertTrue(session.refresh().complete());
            }
            var result = recoveryApi.get(request, account.id(), review.id()).data();
            assertEquals(LiveOrderController.Route.NXT, result.review().terms().venue());
            assertEquals(State.FILLED, result.state());
            assertEquals(1, inbox.list(owner, account).size());
            var http = new MockHttpSession();
            http.setAttribute(AccountSession.ATTRIBUTE, login);
            var stream = mvc.perform(get("/api/accounts/"+account.id()+"/live-notifications/stream")
                    .session(http)).andExpect(request().asyncStarted()).andReturn();
            try {
                for (int i=0; i<100 && !stream.getResponse().getContentAsString().contains("\"venue\""); i++)
                    Thread.sleep(50);
                var data = stream.getResponse().getContentAsString();
                assertTrue(data.contains("\"venue\":\"NXT\""));
                assertTrue(data.contains("\"side\":\"" + side + "\""));
                assertTrue(data.contains("\"remainingQuantity\":0"));
                assertNull(inbox.list(owner, account).getFirst().averageFillPriceKrw());
                assertTrue(data.contains(review.id().toString()));
                assertEquals(1, data.lines().filter("event:live-notification"::equals).count());
            } finally {
                http.invalidate();
                stream.getAsyncResult(5000);
            }
        }
    }

    @Test void unsupportedNxtActionsAndIntegratedOrdersNeverFallBackToKrx() throws Exception {
        allowInstrument();
        var member = new AccountSession(owner, true);
        var http = new MockHttpSession();
        http.setAttribute(AccountSession.ATTRIBUTE, member);
        for (var kind : LiveOrderController.Kind.values()) {
            var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, kind, order.symbol(),
                    Side.BUY, 1, null, null, kind == LiveOrderController.Kind.LIMIT
                    ? MarketKey.Venue.INTEGRATED : MarketKey.Venue.NXT);
            mvc.perform(post("/api/accounts/"+account.id()+"/live-orders/drafts").session(http)
                    .header("X-CSRF-TOKEN", member.csrfToken()).contentType("application/json")
                    .content(json.writeValueAsBytes(terms))).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.reason").value("ROUTE_UNAVAILABLE"));
        }
        assertTrue(kis.requests.isEmpty());
    }
}
