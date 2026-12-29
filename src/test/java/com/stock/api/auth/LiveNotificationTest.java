package com.stock.api.auth;

import com.stock.api.kis.KisCredentials;
import com.stock.api.kis.MockKisConfig;
import com.stock.api.order.execution.ExecutionRecovery;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.guard.JdbcLiveOrderJournal;
import com.stock.api.order.guard.LiveOrderGuard.Draft;
import com.stock.api.order.guard.LiveOrderSender;
import com.stock.api.order.persistence.JdbcLiveInbox;
import com.stock.api.order.port.OrderGateway.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("local")
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
class LiveNotificationTest {
    @Autowired MockMvc mvc;
    @Autowired MockKisConfig.Stub kis;
    @Autowired SocialUserService users;
    @Autowired BrokerAccountService accounts;
    @Autowired JdbcLiveOrderJournal journal;
    @Autowired JdbcLiveInbox inbox;
    @Autowired DataSource database;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate transactions;
    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    private static final Instant NOW = Instant.parse("2026-12-24T01:00:00Z");
    private long owner;
    private AccountSession login;
    private MockHttpSession session;
    private BrokerAccount account;
    private String api;

    private BrokerAccount connect(String number) {
        kis.reply(MockKisConfig.TOKEN);
        kis.reply(MockKisConfig.EMPTY);
        return new BrokerAccount(accounts.connect(owner, new KisCredentials("REAL",
                "fixture-key", "fixture-secret", number, "01", "demo-user")).accountId());
    }

    @BeforeEach void setup() {
        kis.reset();
        owner = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        login = new AccountSession(owner, true);
        session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, login);
        account = connect("00123456");
        api = "/api/accounts/" + account.id() + "/live-notifications";
        kis.reset();
    }

    @AfterEach void cleanup() {
        for (String table : List.of("live_order_alerts", "live_executions", "live_order_events"))
            db.update("DELETE FROM " + table + " WHERE order_id IN (SELECT id FROM live_orders WHERE user_id=?)", owner);
        db.update("DELETE FROM live_orders WHERE user_id=?", owner);
        for (var entry : accounts.list(owner)) accounts.disconnect(owner, entry.accountId());
        db.update("DELETE FROM broker_accounts WHERE user_id=?", owner);
        db.update("DELETE FROM users WHERE id=?", owner);
    }

    @Test void disabledTradingNeverFallsBackToVirtualOrders() throws Exception {
        mvc.perform(get("/api/trading/status").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("DISABLED"))
                .andExpect(jsonPath("$.data.reason").value("LIVE_DISABLED"))
                .andExpect(jsonPath("$.data.orderEnabled").value(false))
                .andExpect(jsonPath("$.data.accountId").doesNotExist());
        mvc.perform(get("/api/trading/status?symbol=010140&venue=NXT").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason").value("LIVE_DISABLED"))
                .andExpect(jsonPath("$.data.instrument.permitted").value(false))
                .andExpect(jsonPath("$.data.instrument.maxQuantity").value(0));
        mvc.perform(post("/api/virtual-orders/drafts").session(session)).andExpect(status().isNotFound());
        assertTrue(kis.requests.isEmpty());
    }

    private LimitOrder submit() {
        var order = new LimitOrder(new Key(account, UUID.randomUUID()), "0001A0", DAY, Side.SELL, 70000, 10);
        var draft = journal.saveDraft(owner, account, new Draft(UUID.randomUUID(), owner, order, NOW));
        assertTrue(journal.claim(draft, NOW));
        return order;
    }

    private long reject() {
        var refusal = new LiveOrderSender.Rejected(submit(), "REFUSED");
        journal.record(refusal);
        journal.record(refusal);
        return inbox.list(owner, account).getFirst().id();
    }

    @Test void sessionConsentOwnershipAndCsrfProtectInboxAndIdempotentReads() throws Exception {
        long id = reject();
        String read = api + "/" + id + "/read";
        mvc.perform(get(api)).andExpect(status().isUnauthorized());
        mvc.perform(get(api + "/stream")).andExpect(status().isUnauthorized());
        var other = new MockHttpSession();
        other.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, false));
        mvc.perform(get(api + "/stream").session(other)).andExpect(status().isForbidden());
        other.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner + 1, true));
        mvc.perform(get(api + "/stream").session(other)).andExpect(status().isNotFound());
        mvc.perform(get(api).session(other).param("userId", "" + owner)).andExpect(status().isNotFound());
        mvc.perform(get(api).session(session)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].kind").value("REJECTION"));
        mvc.perform(get(api).session(session).param("before", "" + id)).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(post(read).session(session)).andExpect(status().isForbidden());
        var second = connect("00123457");
        String secondApi = "/api/accounts/" + second.id() + "/live-notifications";
        mvc.perform(get(secondApi).session(session)).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(post(secondApi + "/" + id + "/read").session(session)
                .header("X-CSRF-TOKEN", login.csrfToken())).andExpect(status().isNotFound());
        assertNull(inbox.list(owner, account).getFirst().readAt());
        mvc.perform(post(read).session(session).header("X-CSRF-TOKEN", login.csrfToken()))
                .andExpect(status().isNoContent());
        var readAt = inbox.list(owner, account).getFirst().readAt();
        assertNotNull(readAt);
        mvc.perform(post(read).session(session).header("X-CSRF-TOKEN", login.csrfToken()))
                .andExpect(status().isNoContent());
        assertEquals(readAt, inbox.list(owner, account).getFirst().readAt());
    }

    @Test void replaySkipsPriorIdAndStreamsCommittedFillAndDirectRejectionUntilRevoked() throws Exception {
        long prior = reject();
        journal.record(new LiveOrderSender.Accepted(submit(), "00012", "0000000007"));
        var scope = new Scope(account, DAY);
        var page = new ExecutionRecovery.Page(scope, "D", """
                {"rt_cd":"0","output1":[{"ord_dt":"20261224","ord_gno_brno":"00012","odno":"0000000007",
                "orgn_odno":"0000000000","pdno":"0001A0","sll_buy_dvsn_cd":"01","ord_qty":"10",
                "tot_ccld_qty":"3","rmn_qty":"7","rjct_qty":"0","cnc_cfrm_qty":"0","cncl_yn":"N"}]}
                """);
        try (var worker = ExecutionRecovery.jdbc(scope, json, (s, c) -> page,
                event -> { throw new IllegalStateException(); }, database)) {
            assertThrows(IllegalStateException.class, worker::refresh);
        }
        var result = mvc.perform(get(api + "/stream").session(session)
                        .header("Last-Event-ID", prior).param("after", "0"))
                .andExpect(request().asyncStarted()).andReturn();
        long next = reject();
        var response = result.getResponse();
        for (int i = 0; i < 100 && !response.getContentAsString().contains("\"kind\":\"REJECTION\""); i++)
            Thread.sleep(50);
        var pending = submit();
        accounts.disconnect(owner, account.id());
        journal.record(new LiveOrderSender.Rejected(pending, "REFUSED"));
        result.getAsyncResult(5000);
        var data = response.getContentAsString();
        assertFalse(data.contains("id:" + prior + "\n"));
        assertTrue(data.contains("id:" + next + "\n"));
        assertEquals(2, data.lines().filter("event:live-notification"::equals).count(), data);
        assertTrue(data.contains("\"kind\":\"FILL\""));
        assertTrue(data.contains("\"cumulative\":3"));
        assertFalse(data.contains("0000000007"));
        assertTrue(kis.requests.isEmpty());
        mvc.perform(get(api).session(session)).andExpect(status().isNotFound());
    }

    @Test void laterRefusalCannotOvertakeAnUncommittedAlertInTheSameAccount() throws Exception {
        var first = submit();
        var second = submit();
        var orderId = journal.find(owner, first.key()).orElseThrow().draft().id();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var entered = new CountDownLatch(1);
            var secondWrite = transactions.execute(status -> {
                JdbcLiveInbox.append(db, orderId, ExecutionRecovery.Kind.REJECTION, 0);
                var task = workers.submit(() -> {
                    entered.countDown();
                    journal.record(new LiveOrderSender.Rejected(second, "REFUSED"));
                });
                assertDoesNotThrow(() -> assertTrue(entered.await(2, TimeUnit.SECONDS)));
                assertThrows(TimeoutException.class, () -> task.get(250, TimeUnit.MILLISECONDS));
                return task;
            });
            secondWrite.get(3, TimeUnit.SECONDS);
        }
        var events = inbox.after(owner, account, 0);
        assertEquals(2, events.size());
        assertEquals(orderId, events.getFirst().orderId());
        assertEquals(List.of(events.getLast()), inbox.after(owner, account, events.getFirst().id()));
    }

    @Test void replacingLoginTerminatesEvenAnIdleStream() throws Exception {
        var result = mvc.perform(get(api + "/stream").session(session)).andExpect(request().asyncStarted()).andReturn();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, true));
        reject();
        result.getAsyncResult(5000);
        assertFalse(result.getResponse().getContentAsString().contains("live-notification"));
    }
}
