package com.stock.api.auth;

import com.stock.api.kis.*;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.guard.JdbcLiveOrderJournal;
import com.stock.api.order.guard.LiveOrderGuard.Draft;
import com.stock.api.order.guard.LiveOrderSender;
import com.stock.api.order.port.OrderGateway.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import com.stock.api.market.web.MarketAccess;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.handler.AbstractUrlHandlerMapping;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The same account and restart guarantees apply to every public feed. */
abstract class ProductionAccountScenarios {
    @Autowired ApplicationContext context;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired MockKisConfig.Stub kis;

    @Test @Transactional void accountFeaturesRequireSignupBeforeReadingAnyData() throws Exception {
        long id = db.queryForObject("INSERT INTO users(status) VALUES ('PENDING') RETURNING id", Long.class);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(id, false));
        for (String path : List.of("/api/auth/privacy", "/api/accounts/1/purchases", "/api/accounts/1/orders",
                "/api/accounts/1/trade-profits", "/api/accounts/1/asset-snapshots", "/api/accounts/1/asset-changes",
                "/api/accounts/1/loss-limit", "/api/accounts/1/performance-reports", "/api/accounts/1/portfolio",
                "/api/accounts/1/target-average", "/api/accounts/1/holdings/screen")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).session(session)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
        }
    }

    @Test @Transactional void ownerCanUseAccountFeaturesWithOrderDispatchDisabled(
            @Autowired BrokerAccountService accounts) throws Exception {
        long owner = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var member = new AccountSession(owner, true);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, member);
        kis.reset();
        try {
            kis.reply(MockKisConfig.TOKEN);
            kis.reply(MockKisConfig.EMPTY);
            var account = accounts.connect(owner, new KisCredentials("REAL",
                    "fixture-key", "fixture-secret", "00123456", "01", "demo-user")).accountId();
            var base = "/api/accounts/" + account;
            var today = LocalDate.now(ZoneId.of("Asia/Seoul"));
            for (String path : List.of("/portfolio", "/holdings/screen?dayChangePct=gte:0")) {
                kis.reply(MockKisConfig.EMPTY);
                mvc.perform(get(base + path).session(session))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.data.accountId").value(account));
            }
            mvc.perform(get(base + "/purchases?symbol=005930").session(session)).andExpect(status().isOk());
            mvc.perform(get(base + "/loss-limit").session(session)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.latestVersion").value(0));
            for (String path : List.of("/asset-snapshots", "/asset-changes", "/performance-reports")) {
                mvc.perform(get(base + path).session(session).param("from", today.toString()).param("to", today.toString()))
                        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
            }
            for (String path : List.of("/orders", "/trade-profits", "/asset-changes", "/performance-reports")) {
                mvc.perform(get(base + path).session(session).param("from", today.minusDays(1).toString())
                                .param("to", today.toString()))
                        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HISTORY_CONSENT_REQUIRED"));
            }
            mvc.perform(put(base + "/loss-limit").session(session))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
            mvc.perform(put(base + "/loss-limit").session(session).header("X-CSRF-TOKEN", member.csrfToken())
                            .contentType("application/json").content("{\"limitKrw\":10000,\"expectedVersion\":0}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.current.limitKrw").value(10000));
            long other = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
            var stranger = new MockHttpSession();
            stranger.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(other, true));
            mvc.perform(get(base + "/loss-limit").session(stranger)).andExpect(status().isNotFound());
        } finally {
            kis.reset();
        }
    }

    @Test void privateNotificationsAndMarketWebSocketAreWiredWithoutDispatch() throws Exception {
        assertNotNull(context.getBean(MarketAccess.class));
        assertNotNull(context.getBean(ExecutionSubscriptions.class));
        assertEquals(ExecutionFeedStatus.Snapshot.IDLE, context.getBean(ExecutionFeedStatus.class).snapshot(1, 1));
        assertTrue(context.getBeansOfType(AbstractUrlHandlerMapping.class).values().stream()
                .map(AbstractUrlHandlerMapping::getHandlerMap).anyMatch(map -> map.containsKey("/ws/market")));
        assertTrue(context.getBeansOfType(KisOrderChannels.class).isEmpty());
        assertTrue(context.getBeansOfType(LiveOrderController.class).isEmpty());
        mvc.perform(get("/api/accounts/1/live-notifications")).andExpect(status().isUnauthorized());
        mvc.perform(get("/ws/market")).andExpect(status().isUnauthorized());
    }

    @Test @Transactional void recoveryRemainsAvailableWhileDispatchRoutesAreAbsent() throws Exception {
        assertNotNull(context.getBean(LiveExecutionRecovery.class));
        assertNotNull(context.getBean(LiveRecoveryController.class));
        long owner = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var session = new MockHttpSession();
        var member = new AccountSession(owner, true);
        session.setAttribute(AccountSession.ATTRIBUTE, member);
        String path = "/api/accounts/1/live-orders/";
        for (var operation : java.util.List.of("drafts", "sell-all/drafts", UUID.randomUUID() + "/submit"))
            mvc.perform(post(path + operation).session(session).header("X-CSRF-TOKEN", member.csrfToken()))
                    .andExpect(operation.equals("drafts") ? status().isMethodNotAllowed() : status().isNotFound());
        mvc.perform(post(path + UUID.randomUUID() + "/recover").session(session))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/trading/status").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.orderEnabled").value(false))
                .andExpect(jsonPath("$.data.mode").value("DISABLED"));
    }

    @Test void restartWithDispatchDisabledReconcilesPriorDayWithoutResending(
            @Autowired BrokerAccountService accounts, @Autowired JdbcLiveOrderJournal journal) throws Exception {
        long user = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var day = LocalDate.now(ZoneId.of("Asia/Seoul")).minusDays(1);
        var time = day.atTime(10, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant();
        var date = day.format(DateTimeFormatter.BASIC_ISO_DATE);
        kis.reset();
        try {
            kis.reply(MockKisConfig.TOKEN);
            kis.reply(MockKisConfig.EMPTY);
            var account = new BrokerAccount(accounts.connect(user, new KisCredentials("REAL",
                    "fixture-key", "fixture-secret", "00123456", "01", "demo-user")).accountId());
            var cash = new LimitOrder(new Key(account, UUID.randomUUID()), "0001A0", day, Side.SELL, 70000, 1);
            var draft = journal.saveDraft(user, account, new Draft(UUID.randomUUID(), user, cash, time));
            assertTrue(journal.claim(draft, time));
            journal.record(new LiveOrderSender.Accepted(cash, "00012", "0000000007"));
            var uncertain = new LimitOrder(new Key(account, UUID.randomUUID()), "0001A0", day, Side.SELL, 70000, 1);
            var missing = journal.saveDraft(user, account, new Draft(UUID.randomUUID(), user, uncertain, time));
            assertTrue(journal.claim(missing, time));
            var cancelId = UUID.randomUUID();
            db.update("""
                    INSERT INTO live_receipt_cancels(id,user_id,account_id,trading_day,client_order_id,
                      original_no,branch,venue,symbol,side,price,original_qty,remaining,filled,quantity,created_at,
                      state,receipt_no,receipt_branch)
                    VALUES(?,?,?,?,?,'0000000008','00012','SOR','0001A0','SELL',70000,1,1,0,1,?,
                           'OPEN','0000000009','00012')
                    """, cancelId, user, account.id(), day, UUID.randomUUID(), java.sql.Timestamp.from(time));
            kis.reset();
            var row = """
                    {"ord_dt":"%s","ord_gno_brno":"00012","odno":"%s","orgn_odno":"%s","ord_tmd":"%s",
                    "pdno":"0001A0","sll_buy_dvsn_cd":"01","ord_qty":"1","ord_unpr":"%s","ord_dvsn_cd":"00",
                    "tot_ccld_qty":"0","tot_ccld_amt":"0","rmn_qty":"0","rjct_qty":"0","cncl_cfrm_qty":"0",
                    "cncl_yn":"","excg_id_dvsn_cd":"SOR"}
                    """;
            kis.reply(200, """
                    {"rt_cd":"0","output1":[%s,%s]}
                    """.formatted(row.formatted(date,"0000000008","0000000000","100000","70000"),
                                  row.formatted(date,"0000000009","0000000008","100002","0")), "D");
            kis.reply(200, """
                    {"rt_cd":"0","output1":[{"ord_dt":"%s","ord_gno_brno":"00012","odno":"0000000007",
                     "orgn_odno":"0000000000","pdno":"0001A0","sll_buy_dvsn_cd":"01","ord_qty":"1",
                     "tot_ccld_qty":"1","rmn_qty":"0","rjct_qty":"0","cnc_cfrm_qty":"0","cncl_yn":"N"}]}
                    """.formatted(date), "D");
            // Another process may be reconciling this account through a private session.
            try (var lease = RecoveryLease.acquire(db.getDataSource(), new Scope(account,day), RecoveryLease.Trigger.DIRECT)) {
                var viewer = new MockHttpSession();
                viewer.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(user,true));
                mvc.perform(get("/api/accounts/" + account.id() + "/live-orders/" + cancelId).session(viewer))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("OPEN"));
                assertTrue(kis.requests.isEmpty());
            }
            // No previous in-memory adapter, browser session or order channel survives.
            try (var fresh = context.getAutowireCapableBeanFactory().createBean(LiveExecutionRecovery.class)) {
                new ProductionRecovery(fresh).run(null);
                for (int i = 0; i < 150 && journal.find(user, draft.id()).orElseThrow().state() != State.FILLED; i++)
                    Thread.sleep(40);
            }
            assertEquals(State.FILLED, journal.find(user, draft.id()).orElseThrow().state());
            assertEquals(State.UNKNOWN, journal.find(user, missing.id()).orElseThrow().state());
            assertEquals("CANCELED", db.queryForObject(
                    "SELECT state FROM live_receipt_cancels WHERE id=?", String.class, cancelId));
            var session = new MockHttpSession();
            var login = new AccountSession(user, true);
            session.setAttribute(AccountSession.ATTRIBUTE, login);
            String path = "/api/accounts/" + account.id() + "/live-orders/" + draft.id();
            mvc.perform(get(path).session(session)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.state").value("FILLED"));
            mvc.perform(post(path + "/recover").session(session).header("X-CSRF-TOKEN", login.csrfToken()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("FILLED"));
            mvc.perform(get("/api/trading/status").session(session)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.accountConnected").value(true))
                    .andExpect(jsonPath("$.data.orderEnabled").value(false));
            assertEquals(2, kis.requests.size());
            assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ")));
        } finally {
            db.update("DELETE FROM live_receipt_cancels WHERE user_id=?", user);
            for (String table : java.util.List.of("live_order_alerts", "live_executions", "live_order_events"))
                db.update("DELETE FROM " + table + " WHERE order_id IN (SELECT id FROM live_orders WHERE user_id=?)", user);
            db.update("DELETE FROM live_orders WHERE user_id=?", user);
            for (var entry : accounts.list(user)) accounts.disconnect(user, entry.accountId());
            db.update("DELETE FROM broker_accounts WHERE user_id=?", user);
            db.update("DELETE FROM users WHERE id=?", user);
        }
    }
}
