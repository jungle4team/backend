package com.stock.api.auth;

import static com.stock.api.kis.MockKisConfig.*;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stock.api.kis.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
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
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("local")
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
class BrokerAccountTests {
    private static final String API = "/api/accounts";
    private static final String INPUT = """
            {"environment":"MOCK","appKey":"fixture-key","appSecret":"fixture-secret",
            "accountNumber":"00123456","productCode":"01","htsId":"demo-user"}
            """;
    private static final String FIRST = """
            {"rt_cd":"0","output1":[{"pdno":"005930","prdt_name":"삼성전자","hldg_qty":"10",
            "ord_psbl_qty":"0","pchs_avg_pric":"70000.11","prpr":"73500","fltt_rt":"-0.4",
            "evlu_pfls_amt":"34998.90","evlu_pfls_rt":"5.00"},{"hldg_qty":"0"}],
            "output2":[{"dnca_tot_amt":"99000"}],"ctx_area_fk100":"key ","ctx_area_nk100":"next+1"}
            """;
    @Autowired MockMvc mvc;
    @Autowired Stub kis;
    @Autowired SocialUserService users;
    @Autowired BrokerAccountService accounts;
    @Autowired JdbcTemplate db;
    @Autowired KisTokenProvider tokens;
    @Autowired ObjectMapper json;
    private final List<Long> created = new ArrayList<>();
    private AccountSession member;

    private AccountSession member(boolean consented) {
        long id = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        created.add(id);
        return new AccountSession(id, consented);
    }

    @BeforeEach void setup() {
        kis.reset();
        member = member(true);
    }

    @AfterEach void cleanup() {
        for (long id : created) {
            for (var account : accounts.list(id)) accounts.disconnect(id, account.accountId());
            db.update("DELETE FROM broker_accounts WHERE user_id = ?", id);
            db.update("DELETE FROM users WHERE id = ?", id);
        }
    }

    private MockHttpSession session(AccountSession principal) {
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, principal);
        return session;
    }

    private MockHttpServletRequestBuilder connect(String input) {
        return post(API).contentType("application/json").content(input)
                .session(session(member)).header("X-CSRF-TOKEN", member.csrfToken());
    }

    private long link() throws Exception {
        kis.reply(TOKEN);
        kis.reply(EMPTY);
        var response = mvc.perform(connect(INPUT)).andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.status").value("CONNECTED"))
                .andExpect(content().string(not(containsString("fixture"))))
                .andExpect(content().string(not(containsString("00123456"))))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data").path("accountId").asLong();
    }

    @Test void sessionConsentCsrfAndInputAreRequiredBeforeKis() throws Exception {
        mvc.perform(get(API).param("userId", "1")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(get(API).session(session(member(false)))).andExpect(status().isForbidden());
        mvc.perform(post(API).session(session(member)).contentType("application/json").content(INPUT))
                .andExpect(status().isForbidden());
        mvc.perform(connect(INPUT.replace("MOCK", "REAL"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(connect(INPUT.replace("00123456", "1"))).andExpect(status().isBadRequest());
        mvc.perform(get(API).session(session(member))).andExpect(jsonPath("$.data").isEmpty());
        assertTrue(kis.requests.isEmpty());
    }

    @Test void encryptsAndReusesAccountAndCombinesAllPages() throws Exception {
        long id = link();
        assertTrue(kis.requests.getFirst().contains("POST /oauth2/tokenP"));
        assertTrue(kis.requests.get(1).contains("CANO=00123456&ACNT_PRDT_CD=01"));
        assertTrue(kis.requests.get(1).contains("VTTC8434R"));
        var ciphertext = db.queryForObject("""
                SELECT ciphertext FROM broker_account_credentials WHERE broker_account_id = ?
                """, byte[].class, id);
        for (String field : List.of("fixture-key", "fixture-secret", "00123456", "demo-user")) {
            assertFalse(new String(ciphertext, StandardCharsets.ISO_8859_1).contains(field));
        }
        assertNotNull(db.queryForObject("SELECT kis_connected_at FROM users WHERE id = ?",
                java.sql.Timestamp.class, member.userId()));
        kis.reply(EMPTY);
        mvc.perform(connect(INPUT)).andExpect(status().isOk()).andExpect(jsonPath("$.data.accountId").value(id));
        mvc.perform(get(API).session(session(member))).andExpect(jsonPath("$.data.length()").value(1));
        tokens.evict(id);
        kis.reply(TOKEN);
        kis.reply(200, FIRST, "F");
        kis.reply(200, EMPTY, "E");
        mvc.perform(get(API + "/" + id + "/balance").session(session(member)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.depositKrw").value(99000))
                .andExpect(jsonPath("$.data.holdings.length()").value(1))
                .andExpect(jsonPath("$.data.holdings[0].quantity").value(10))
                .andExpect(jsonPath("$.data.holdings[0].symbol").value("005930"))
                .andExpect(jsonPath("$.data.holdings[0].averagePriceKrw").value(70000.11));
        assertEquals(6, kis.requests.size());
        assertTrue(kis.requests.getLast().contains("CTX_AREA_FK100=key%20&CTX_AREA_NK100=next%2B1"));
        assertTrue(kis.requests.getLast().contains("VTTC8434R N Bearer sample-token"));
    }

    @Test void anotherUserOrDisconnectedAccountCannotTriggerLookup() throws Exception {
        long id = link();
        kis.reset();
        var other = member(true);
        String path = API + "/" + id + "/balance";
        mvc.perform(get(path).session(session(other)).param("userId", "" + member.userId()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        accounts.disconnect(member.userId(), id);
        mvc.perform(get(path).session(session(member))).andExpect(status().isNotFound());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM broker_account_credentials WHERE broker_account_id = ?",
                Integer.class, id));
        assertNull(db.queryForObject("SELECT kis_connected_at FROM users WHERE id = ?",
                java.sql.Timestamp.class, member.userId()));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void tamperBlocksEvenCachedToken() throws Exception {
        long id = link();
        kis.reset();
        db.update("""
                UPDATE broker_account_credentials SET ciphertext = set_byte(ciphertext, 0, get_byte(ciphertext, 0) # 1)
                WHERE broker_account_id = ?
                """, id);
        mvc.perform(get(API + "/" + id + "/balance").session(session(member)))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void refusalAndMalformedResponsesLeaveNoConnection() throws Exception {
        kis.reply(TOKEN);
        kis.reply(403, "{\"msg1\":\"fixture-secret\"}", "");
        mvc.perform(connect(INPUT)).andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("fixture-secret"))));
        kis.reply(TOKEN);
        kis.reply(200, FIRST, "M");
        kis.reply(200, FIRST, "M");
        mvc.perform(connect(INPUT)).andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("BAD_GATEWAY"));
        assertTrue(accounts.list(member.userId()).isEmpty());
    }

    @Test void expiredTokenOnlyRetriesOnceAndNeverReturnsPartialBalance() throws Exception {
        String path = API + "/" + link() + "/balance";
        kis.reset();
        kis.reply(500, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(TOKEN);
        kis.reply(200, FIRST, "M");
        kis.reply(504, "", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value("GATEWAY_TIMEOUT")).andExpect(jsonPath("$.data").doesNotExist());
        assertEquals(4, kis.requests.size());
        kis.reply(500, "{\"msg_cd\":\"EGW00201\"}", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
        kis.reply(200, "{\"rt_cd\":\"0\",\"output1\":[]}", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway());
    }

    @Test void repeatedExpiryStopsAfterOneRetry() throws Exception {
        String path = API + "/" + link() + "/balance";
        kis.reset();
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(TOKEN);
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway());
        assertEquals(3, kis.requests.size());
        kis.reply(403, "{\"error_code\":\"EGW00133\"}", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isServiceUnavailable());
        mvc.perform(get(path).session(session(member))).andExpect(status().isServiceUnavailable());
        assertEquals(4, kis.requests.size());
    }

    @Test void emptyBalanceIsSuccessAndInvalidCredentialsAreNotCached() throws Exception {
        long id = link();
        kis.reset();
        kis.reply(403, "", "");
        mvc.perform(connect(INPUT.replace("fixture-secret", "incorrect"))).andExpect(status().isForbidden());
        kis.reply(EMPTY);
        mvc.perform(get(API + "/" + id + "/balance").session(session(member)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.holdings").isEmpty())
                .andExpect(jsonPath("$.data.depositKrw").value(123456));
        assertEquals(2, kis.requests.size());
    }

    @Test void simultaneousConnectionsShareOneTokenAndOneAccount() throws Exception {
        kis.reply(TOKEN);
        kis.reply(EMPTY);
        kis.reply(EMPTY);
        var input = json.readValue(INPUT, KisCredentials.class);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CyclicBarrier(2);
            Callable<BrokerAccountService.Connection> task = () -> {
                start.await(5, TimeUnit.SECONDS);
                return accounts.connect(member.userId(), input);
            };
            var a = pool.submit(task);
            var b = pool.submit(task);
            assertEquals(a.get().accountId(), b.get().accountId());
            assertNotEquals(a.get().created(), b.get().created());
        }
        assertEquals(3, kis.requests.size());
        assertEquals(1, accounts.list(member.userId()).size());
    }
}
