package com.stock.api.auth;

import com.stock.api.kis.MockKisConfig;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture", "TERMS_VERSION=consent-v2"})
@ActiveProfiles({"local", "google"})
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
class PrivacyTests {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired SocialUserService users;
    @Autowired PrivacyService privacy;
    @Autowired MockKisConfig.Stub kis;
    private AccountSession owner;
    private AccountSession other;
    private final MockHttpSession session = new MockHttpSession();
    private static final String CONFIRM = "X-Confirm-Deletion";
    private static final String CSRF = "X-CSRF-TOKEN";

    private AccountSession member() {
        long id = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        db.update("UPDATE users SET status='ACTIVE' WHERE id=?", id);
        db.update("""
                INSERT INTO user_consents(user_id,version,kind,accepted)
                SELECT ?, 'consent-v2', kind, true FROM unnest(ARRAY['svc','risk','views','acts','asks']) kind
                """, id);
        return new AccountSession(id, true);
    }

    @BeforeEach void setup() {
        kis.reset();
        owner = member();
        other = member();
        session.setAttribute(AccountSession.ATTRIBUTE, owner);
    }

    @AfterEach void cleanup() {
        for (var user : List.of(owner, other)) {
            if (count("SELECT count(*) FROM users WHERE id=?", user.userId()) != 0) privacy.withdraw(user);
        }
        kis.reset();
    }

    private int count(String sql, Object... args) {
        return db.queryForObject(sql, Integer.class, args);
    }

    private MockHttpServletRequestBuilder request(MockHttpServletRequestBuilder builder) {
        return builder.session(session).header(CSRF, owner.csrfToken());
    }

    private long connect(String number, boolean importHistory) throws Exception {
        kis.reset();
        kis.reply(MockKisConfig.TOKEN);
        kis.reply(MockKisConfig.EMPTY);
        var post = request(post("/api/accounts")).contentType("application/json").content("""
                {"environment":"REAL","appKey":"fixture-key","appSecret":"fixture-secret",
                 "accountNumber":"%s","productCode":"01","htsId":"demo-user"}
                """.formatted(number));
        if (importHistory) post.param("importPastYear", "true");
        mvc.perform(post).andExpect(status().isCreated());
        kis.reset();
        return db.queryForObject("SELECT max(id) FROM broker_accounts WHERE user_id=?", Long.class, owner.userId());
    }

    private void activity(long user, Long account, String type, String kinds) {
        db.update("""
                INSERT INTO optional_activity_records(user_id,broker_account_id,record_type,source_kinds,payload)
                VALUES (?,?,?,string_to_array(?,','),'{}')
                """, user, account, type, kinds);
    }

    private UUID ledger(long account) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,quantity,limit_price,state)
                VALUES (?,?,?,?,current_date,'005930','BUY',1,1000,'DRAFT')
                """, id, owner.userId(), account, UUID.randomUUID());
        db.update("INSERT INTO live_order_events(order_id,event_type) VALUES (?, 'DRAFT')", id);
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state,filled_amount_krw)
                VALUES (?,1,0,0,0,'FILLED',1000)
                """, id);
        db.update("INSERT INTO live_order_alerts(order_id,kind,cumulative) VALUES (?, 'FILL',1)", id);
        db.update("""
                INSERT INTO asset_snapshots(broker_account_id,trading_date,total_assets_krw,deposit_krw,
                    d2_estimated_deposit_krw,holdings_value_krw,purchase_amount_krw,evaluation_pnl_krw,fetched_at)
                VALUES (?,current_date,1000,0,0,1000,1000,0,now())
                """, account);
        db.update("""
                INSERT INTO asset_snapshot_positions(asset_snapshot_id,symbol,quantity,average_price_krw,purchase_amount_krw,
                    valuation_price_krw,evaluation_amount_krw,evaluation_pnl_krw)
                SELECT id,'005930',1,1000,1000,1000,1000,0 FROM asset_snapshots WHERE broker_account_id=?
                """, account);
        db.update("""
                INSERT INTO trading_history_days(broker_account_id,trading_day,fetched_at,checked_at)
                VALUES (?,current_date-2,now(),now())
                """, account);
        activity(owner.userId(), account, "ANALYSIS", "acts");
        return id;
    }

    @Test void deletesDependentRecordsFromTheCombinedAccountSchema() throws Exception {
        Assumptions.assumeTrue(count("""
                SELECT count(*) FROM information_schema.tables WHERE table_schema=current_schema()
                AND table_name IN ('live_receipt_cancels','trade_reasons','cash_flow_windows','loss_limit_policies')
                """) == 4, "Requires the combined V22–V27 schema");
        long account = connect("00123456", true);
        var order = ledger(account);
        var reason = UUID.randomUUID();
        db.update("INSERT INTO trade_reasons(id,order_id) VALUES (?,?)", reason, order);
        db.update("INSERT INTO trade_reason_versions(reason_id,version,memo) VALUES (?,1,'fixture')", reason);
        db.update("""
                INSERT INTO live_receipt_cancels(id,user_id,account_id,trading_day,client_order_id,original_no,branch,
                    venue,symbol,side,price,original_qty,remaining,filled,quantity,created_at,state)
                VALUES (?,?,?,current_date,?,'0000000001','00001','KRX','005930','BUY',1000,1,1,0,1,now(),'DRAFT')
                """, UUID.randomUUID(), owner.userId(), account, UUID.randomUUID());
        db.update("""
                INSERT INTO asset_snapshots(broker_account_id,trading_date,total_assets_krw,deposit_krw,
                    d2_estimated_deposit_krw,holdings_value_krw,purchase_amount_krw,evaluation_pnl_krw,fetched_at)
                VALUES (?,current_date-1,0,0,0,0,0,0,now()-interval '1 day')
                """, account);
        db.update("""
                INSERT INTO cash_flow_windows VALUES (?,current_date,current_date-1,now()-interval '1 day',now(),1,now())
                """, account);
        db.update("""
                INSERT INTO cash_flow_entries VALUES (?,current_date,'fixture',now()-interval '1 hour','DEPOSIT',1000)
                """, account);
        db.update("INSERT INTO loss_limit_policies VALUES (?,1,1000,now(),now())", account);
        db.update("INSERT INTO loss_limit_observations VALUES (?,1,now(),10,'ORDER_GROSS_LOSS_V1')", account);
        mvc.perform(request(delete("/api/auth/consents/acts")).header(CONFIRM, "revoke-acts-v1"))
                .andExpect(status().isNoContent());
        assertEquals(1, count("SELECT count(*) FROM trade_reason_versions WHERE reason_id=?", reason));
        mvc.perform(request(delete("/api/accounts/" + account)).header(CONFIRM, "disconnect-v1"))
                .andExpect(status().isNoContent());
        assertEquals(0, count("SELECT count(*) FROM trade_reason_versions WHERE reason_id=?", reason));
        assertEquals(0, count("SELECT count(*) FROM live_receipt_cancels WHERE account_id=?", account));
        assertEquals(0, count("SELECT count(*) FROM cash_flow_entries WHERE broker_account_id=?", account));
        assertEquals(0, count("SELECT count(*) FROM loss_limit_observations WHERE broker_account_id=?", account));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void disconnectAndKeyDeletionEraseOnlyTheConfirmedAccountAndCannotRestoreIt() throws Exception {
        long first = connect("00123456", true);
        long second = connect("00123457", false);
        var order = ledger(first);
        ledger(second);
        String target = "/api/accounts/" + first;
        mvc.perform(get("/api/auth/privacy").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.disconnect.confirmation").value("disconnect-v1"))
                .andExpect(jsonPath("$.data.accounts[0].importPastYear").value(true))
                .andExpect(jsonPath("$.data.accounts[1].importPastYear").value(false));
        mvc.perform(delete(target)).andExpect(status().isUnauthorized());
        mvc.perform(delete(target).session(session).header(CONFIRM, "disconnect-v1")).andExpect(status().isForbidden());
        mvc.perform(request(delete(target))).andExpect(status().isBadRequest());
        mvc.perform(request(delete(target)).header(CONFIRM, "withdraw-v1")).andExpect(status().isBadRequest());
        var stranger = new MockHttpSession();
        stranger.setAttribute(AccountSession.ATTRIBUTE, other);
        mvc.perform(delete(target).session(stranger).header(CSRF, other.csrfToken()).header(CONFIRM, "disconnect-v1")
                .param("userId", Long.toString(owner.userId()))).andExpect(status().isNotFound());
        mvc.perform(request(delete(target)).header(CONFIRM, "disconnect-v1")).andExpect(status().isNoContent());
        for (String table : List.of("asset_snapshots", "trading_history_days", "broker_account_credentials",
                "optional_activity_records")) {
            String sql = "SELECT count(*) FROM " + table + " WHERE broker_account_id=?";
            assertEquals(0, count(sql, first));
            assertEquals(1, count(sql, second));
        }
        assertEquals(0, count("SELECT count(*) FROM live_order_events WHERE order_id=?", order));
        assertEquals(0, count("SELECT count(*) FROM broker_accounts WHERE id=?", first));
        mvc.perform(get(target + "/balance").session(session)).andExpect(status().isNotFound());
        mvc.perform(request(delete("/api/accounts/" + second + "/credentials")).header(CONFIRM, "disconnect-v1"))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/auth/me").session(session)).andExpect(jsonPath("$.data.kisConnected").value(false));
        assertTrue(kis.requests.isEmpty());
        long fresh = connect("00123456", false);
        assertNotEquals(first, fresh);
        assertEquals(0, count("SELECT count(*) FROM trading_history_days WHERE broker_account_id=?", fresh));
        assertEquals(0, count("SELECT count(*) FROM broker_accounts WHERE id=? AND history_consent_at IS NOT NULL", fresh));
    }

    @Test void removingAccountDoesNotRefillTodaysMemberBuyLimit() throws Exception {
        var day = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        var journal = new com.stock.api.order.guard.JdbcLiveOrderJournal(db.getDataSource());
        var key = new com.stock.api.market.model.MarketKey("005930",
                com.stock.api.market.model.MarketKey.Venue.KRX, day);
        long account = connect("00123456", false);
        var id = ledger(account);
        db.update("""
                UPDATE live_orders SET trading_day=?, state='FILLED',broker_branch='00001',broker_order_no='0000000001'
                WHERE id=?
                """, day, id);
        db.update("""
                INSERT INTO live_buy_limits(user_id,trading_day,per_order,daily_amount,daily_orders,loss_limit_reached)
                VALUES (?,?,2000,5000,4,false)
                """, owner.userId(), day);
        var before = journal.buyLimits(owner.userId(), key);
        assertEquals(4000, before.dailyRemaining());
        assertEquals(3, before.ordersRemaining());
        mvc.perform(request(delete("/api/accounts/" + account)).header(CONFIRM, "disconnect-v1"))
                .andExpect(status().isNoContent());
        assertEquals(before, journal.buyLimits(owner.userId(), key));
        assertEquals(0, count("SELECT count(*) FROM live_orders WHERE id=?", id));
    }

    @Test void consentRevocationErasesOnlyMatchingInputsAndResultsAndStopsDelayedEvents() throws Exception {
        long user = owner.userId();
        // An older, still-accepted choice must not authorize a write after the current one is revoked.
        db.update("INSERT INTO user_consents(user_id,version,kind,accepted) VALUES (?, 'local-v1', 'views', true)", user);
        mvc.perform(get("/api/auth/privacy").session(session))
                .andExpect(jsonPath("$.data.consents.views.accepted").value(true));
        long account = connect("00123456", false);
        var order = ledger(account);
        activity(user, null, "EVENT", "views");
        activity(user, account, "ANALYSIS", "views,acts");
        activity(other.userId(), null, "EVENT", "views");
        String path = "/api/auth/consents/views";
        mvc.perform(request(delete("/api/auth/consents/svc")).header(CONFIRM, "revoke-svc-v1"))
                .andExpect(status().isBadRequest());
        mvc.perform(request(delete(path)).header(CONFIRM, "revoke-asks-v1")).andExpect(status().isBadRequest());
        mvc.perform(request(delete(path)).header(CONFIRM, "revoke-views-v1")).andExpect(status().isNoContent());
        mvc.perform(get("/api/auth/privacy").session(session)).andExpect(jsonPath("$.data.consents.views.accepted").value(false));
        assertEquals(1, count("SELECT count(*) FROM optional_activity_records WHERE user_id=?",user));
        assertEquals(1, count("SELECT count(*) FROM optional_activity_records WHERE user_id=?",other.userId()));
        assertEquals(1, count("SELECT count(*) FROM live_orders WHERE id=?",order));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> activity(user,null,"EVENT","views"));
        assertEquals(1, count("SELECT count(*) FROM user_consents WHERE user_id=? AND version='local-v1' AND accepted", user));
        mvc.perform(request(put(path))).andExpect(status().isNoContent());
        assertEquals(1, count("SELECT count(*) FROM optional_activity_records WHERE user_id=?",user));
        activity(user,null,"EVENT","views");
        assertTrue(kis.requests.isEmpty());
    }

    @Test void historyWithdrawalDropsImportedRevisionsAndKeepsLinkedDays() throws Exception {
        long id = connect("00123456", false);
        String path = "/api/accounts/" + id + "/history-consent";
        mvc.perform(request(put(path))).andExpect(status().isNoContent());
        db.update("""
                INSERT INTO trading_history_days(broker_account_id,trading_day,fetched_at,checked_at,is_current)
                SELECT id,(created_at AT TIME ZONE 'Asia/Seoul')::date - n,now(),now(),live
                FROM broker_accounts CROSS JOIN (VALUES(0,true),(1,true),(1,false)) t(n,live) WHERE id=?
                """, id);
        String reports = "/api/accounts/" + id + "/performance-reports";
        var day = db.queryForObject("SELECT (created_at AT TIME ZONE 'Asia/Seoul')::date FROM broker_accounts WHERE id=?",
                java.time.LocalDate.class, id);
        String linked = day.toString();
        String previous = day.minusDays(1).toString();
        mvc.perform(get(reports).session(session).param("from", previous).param("to", linked))
                .andExpect(status().isOk());
        mvc.perform(request(delete(path)).header(CONFIRM, "history-v1")).andExpect(status().isNoContent());
        mvc.perform(get(reports).session(session).param("from", previous).param("to", linked))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HISTORY_CONSENT_REQUIRED"));
        mvc.perform(get(reports).session(session).param("from", linked).param("to", linked))
                .andExpect(status().isOk());
        assertEquals(1, count("SELECT count(*) FROM trading_history_days WHERE broker_account_id=?", id));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void dispatchConflictRollsBackAllAccountsAndWithdrawalNeverTouchesAnotherMember() throws Exception {
        long first = connect("00123456", false);
        long second = connect("00123457", true);
        ledger(first);
        var order = ledger(second);
        db.update("UPDATE live_orders SET state='SUBMITTING' WHERE id=?", order);
        try {
            mvc.perform(request(delete("/api/auth/me")).header(CONFIRM, "withdraw-v1")).andExpect(status().isConflict());
            assertEquals(2, count("SELECT count(*) FROM broker_accounts WHERE user_id=?", owner.userId()));
            assertEquals(2, count("SELECT count(*) FROM asset_snapshots WHERE broker_account_id IN (?,?)", first, second));
        } finally {
            db.update("UPDATE live_orders SET state='REJECTED' WHERE id=?", order);
        }
        mvc.perform(request(delete("/api/auth/me")).header(CONFIRM, "withdraw-v1")).andExpect(status().isNoContent());
        assertEquals(0, count("SELECT count(*) FROM users WHERE id=?", owner.userId()));
        assertEquals(1, count("SELECT count(*) FROM users WHERE id=?", other.userId()));
        assertTrue(kis.requests.isEmpty());
    }
}
