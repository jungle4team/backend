package com.stock.api.auth;

import com.stock.api.kis.*;
import com.stock.api.kis.ratelimit.KisRestExecutor;
import com.stock.api.kis.ratelimit.KisRestTransport;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.quote.KisQuoteSource;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.guard.JdbcLiveOrderJournal;
import com.stock.api.order.guard.JdbcLiveActions;
import com.stock.api.order.kis.KisOrder;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc
@SpringBootTest(properties={"orders.live.enabled=true", "market.krx.sessions[2026-12-24].open=09:00",
        "market.krx.sessions[2026-12-24].close=15:30"})
@ActiveProfiles("local")
@Import({MockKisConfig.class,KisOrderFlowTest.Wiring.class})
class KisOrderFlowTest {
    @TestConfiguration(proxyBeanMethods=false)
    static class Wiring {
        @Bean
        KisOrderChannels testChannels(MockKisConfig.Stub kis, KisAccountResolver resolver, KisVault vault,
                                      KisTokenProvider tokens, ObjectMapper json) {
            return kis.channels(resolver, vault, tokens, json, Clock.fixed(NOW, ZoneOffset.UTC));
        }

        @Bean
        LiveMarketHealth testFeed() {
            return (user, account, key) -> key.equals(new MarketKey("0001A0",MarketKey.Venue.KRX,DAY));
        }

        @Bean
        LiveOrderController.Server testServer(KisOrderChannels channels) {
            var rules = new LiveOrderController.Rules() {
                public Mode mode() { return Mode.LIVE; }
                public boolean locked(long user, BrokerAccount account) { return false; }
                public LiveOrderController.Limits limits(long user, BrokerAccount account, MarketKey key, long price) {
                    return new LiveOrderController.Limits(true,100,100);
                }
            };
            return new LiveOrderController.Server(rules, Clock.fixed(NOW,ZoneOffset.UTC), Duration.ofSeconds(3), channels);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired LiveOrderController.Server wired;
    @Autowired KrxOrderMarket marketData;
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
    private Runnable onMarket = () -> {};
    private InstantSource marketClock = InstantSource.fixed(NOW);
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
            public java.util.function.Supplier<Market> prepareMarketPrice(long user, BrokerAccount broker, MarketKey key) {
                return () -> market(user, broker, key, 0);
            }
            public boolean tradingLocked(long user, BrokerAccount broker) { return locked; }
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
                var client = kis.reads(resolver, vault, tokens, json, rest);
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
               "fltt_rt":"0","evlu_pfls_amt":"0","evlu_pfls_rt":"0","evlu_amt":"350000"},
              {"pdno":"005930","prdt_name":"B","hldg_qty":"1","pchs_avg_pric":"100000","prpr":"100000",
               "fltt_rt":"0","evlu_pfls_amt":"0","evlu_pfls_rt":"0","evlu_amt":"100000"}],
             "output2":[{"dnca_tot_amt":"550000","prvs_rcdl_excc_amt":"550000","tot_evlu_amt":"1000000",
               "evlu_amt_smtl_amt":"450000","evlu_pfls_smtl_amt":"0"}]}
            """;

    @Test void limitReviewRepricesExistingSharesAndFreezesFirstBalanceForRetryAndSubmit() throws Exception {
        var session = new MockHttpSession();
        var member = new AccountSession(owner, true);
        session.setAttribute(AccountSession.ATTRIBUTE, member);
        String endpoint = "/api/accounts/" + account.id() + "/live-orders";
        String terms = """
                {"clientOrderId":"%s","tradingDay":"2026-12-24","kind":"LIMIT",
                 "symbol":"0001A0","side":"BUY","quantity":2,"limitPrice":71000}
                """.formatted(UUID.randomUUID());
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
        assertEquals(1,kis.requests.size());
        assertTrue(kis.requests.getFirst().contains("TTTC8434R"));
        for (String tampered : List.of(review.toString().replace("142000","142001"),
                review.toString().replace("49.45","49.46"))) {
            mvc.perform(post(path+"/submit").session(session).header("X-CSRF-TOKEN",member.csrfToken())
                    .contentType("application/json").content("{\"review\":"+tampered+",\"confirmed\":true}"))
                    .andExpect(status().isConflict());
        }
        assertEquals(1,kis.requests.size());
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
            var client = kis.reads(resolver, vault, tokens, json, rest);
            var market = new KrxOrderMarket(new KisQuoteSource(client, schedule), schedule, Optional.of(new Wiring().testFeed()));
            try (var channels = kis.channels(resolver, vault, tokens, json, clock, rest)) {
                var server = new LiveOrderController.Server(new Wiring().testServer(channels).rules(),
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
                    // Calendar, price, session and portfolio can exhaust the quote age before review.
                    var stale = assertThrows(IllegalStateException.class,
                            () -> controller.draft(request, account.id(), terms));
                    assertEquals("Market unavailable", stale.getMessage());
                    assertEquals(4, kis.requests.size());
                    assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET")));
                    // Isolate submission with a previously reviewed draft. Retain the same shared budget
                    // for every controller read and the POST reservation in submit.
                    kis.reply(PORTFOLIO);
                    var draft = actions(channels).draftForReview(new KisOrder.Revise(
                            new Key(account, terms.clientOrderId()), DAY, order.key(), new KisOrder.Limit(71000), 3));
                    review = controller.get(request, account.id(), draft.review().id()).data().review();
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
                    assertEquals(6, kis.requests.size());
                    assertTrue(kis.requests.getLast().contains("TTTC0084R"));
                    assertBlocked(review.id());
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
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 3})
    void newLimitBuyWithSharedRestBudget(int calls) {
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
            var client = kis.reads(resolver, vault, tokens, json, rest);
            var market = new KrxOrderMarket(new KisQuoteSource(client, schedule), schedule, Optional.of(new Wiring().testFeed()));
            try (var channels = kis.channels(resolver, vault, tokens, json, clock, rest)) {
                var server = new LiveOrderController.Server(wired.rules(),
                        clock, Duration.ofSeconds(3), channels);
                var controller = new LiveOrderController(server, market, resolver, journal, database, client);
                var terms = new LiveOrderController.Terms(UUID.randomUUID(), DAY, LiveOrderController.Kind.LIMIT,
                        order.symbol(), Side.BUY, 1, 70000L, null);
                kis.reply(PORTFOLIO);
                var review = controller.draft(request, account.id(), terms).data().review();
                var confirmed = new LiveOrderController.Confirmation(review, true);
                kis.reset();
                kis.reply("""
                        {"rt_cd":"0","output":[{"bass_dt":"20261224","opnd_yn":"Y"}]}
                        """);
                quote("20", false, clock);
                capacity(10, 10);
                quote("20", false, clock);
                accepted(7);
                if (calls == 1) {
                    var stale = assertThrows(IllegalStateException.class,
                            () -> controller.submit(request, account.id(), review.id(), confirmed));
                    assertEquals("Stale or interrupted market", stale.getMessage());
                    assertEquals(7, kis.requests.size());
                    assertBlocked(review.id());
                } else {
                    assertEquals(State.OPEN, controller.submit(request, account.id(), review.id(), confirmed).data().state());
                    assertEquals(7, kis.requests.stream().filter(r -> r.startsWith("GET")).count());
                    assertEquals(1, kis.requests.stream().filter(r -> r.startsWith("POST")).count());
                }
            }
        }
    }

    private LiveOrderController viController(MockHttpServletRequest request) {
        var login = new AccountSession(owner, true);
        request.getSession().setAttribute(AccountSession.ATTRIBUTE, login);
        request.setAttribute(AccountSession.ATTRIBUTE, login);
        // Do not share the cached trading day with other tests.
        var schedule = new KrxSessions(Map.of(DAY,
                new KrxSessions.Hours(LocalTime.of(9, 0), LocalTime.of(15, 30))));
        var market = new KrxOrderMarket(new KisQuoteSource(reads, schedule), schedule, Optional.of(new Wiring().testFeed()));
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

    @Test void liveApiChecksSessionCsrfExactTermsAndExplicitConfirmationBeforeMarketPost() throws Exception {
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

        // A second order enters closing auction while the capacity read is in progress.
        var limit = """
                {"clientOrderId":"%s","tradingDay":"2026-12-24","kind":"LIMIT",
                 "symbol":"0001A0","side":"SELL","quantity":2,"limitPrice":70000}
                """.formatted(UUID.randomUUID());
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
}
