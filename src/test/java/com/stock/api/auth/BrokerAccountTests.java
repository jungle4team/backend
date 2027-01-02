package com.stock.api.auth;

import static com.stock.api.kis.MockKisConfig.*;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stock.api.kis.*;
import com.stock.api.kis.KisReadRequest.CurrentPrice;
import com.stock.api.kis.KisReadRequest.DetailedQuote;
import com.stock.api.kis.KisReadRequest.Market;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {"market.server.sharing-enabled=true", "market.server.app-key=market-key",
        "market.server.app-secret=market-secret"})
@ActiveProfiles("local")
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
class BrokerAccountTests {
    private static final String API = "/api/accounts";
    private static final String INPUT = """
            {"environment":"REAL","appKey":"fixture-key","appSecret":"fixture-secret",
            "accountNumber":"00123456","productCode":"01","htsId":"demo-user"}
            """;
    private static final String FIRST = """
            {"rt_cd":"0","output1":[{"pdno":"005930","prdt_name":"삼성전자","hldg_qty":"10",
            "ord_psbl_qty":"0","pchs_avg_pric":"70000.11","pchs_amt":"700001.10","prpr":"73500","fltt_rt":"-0.4",
            "evlu_amt":"735000","evlu_pfls_amt":"34998.90","evlu_pfls_rt":"5.00"},{"hldg_qty":"0"}],
            "output2":[{"dnca_tot_amt":"99000","nxdy_excc_amt":"95000","prvs_rcdl_excc_amt":"91000",
            "tot_evlu_amt":"826000","nass_amt":"806000","pchs_amt_smtl_amt":"700001.10",
            "evlu_amt_smtl_amt":"735000","evlu_pfls_smtl_amt":"34998.90"}],
            "ctx_area_fk100":"key ","ctx_area_nk100":"next+1"}
            """;
    @Autowired MockMvc mvc;
    @Autowired Stub kis;
    @Autowired com.stock.api.kis.KisServerQuotes quotes;
    @Autowired SocialUserService users;
    @Autowired BrokerAccountService accounts;
    @Autowired KisAccountResolver resolver;
    @Autowired JdbcTemplate db;
    @Autowired KisTokenProvider tokens;
    @Autowired KisAuthenticatedClient client;
    @Autowired ObjectMapper json;
    private final List<Long> created = new ArrayList<>();
    private AccountSession member;

    private AccountSession member(boolean consented) {
        long id = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        created.add(id);
        return new AccountSession(id, consented);
    }

    @BeforeEach void setup() {
        MockKisConfig.prepareQuotes(quotes, kis);
        member = member(true);
    }

    @AfterEach void cleanup() {
        for (long id : created) {
            for (var account : accounts.list(id)) accounts.disconnect(id, account.accountId());
            db.update("""
                    DELETE FROM broker_account_credentials WHERE broker_account_id IN
                    (SELECT id FROM broker_accounts WHERE user_id = ? AND is_mock)
                    """, id);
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
                .andExpect(jsonPath("$.data.environment").value("REAL"))
                .andExpect(jsonPath("$.data.status").value("CONNECTED"))
                .andExpect(content().string(not(containsString("fixture"))))
                .andExpect(content().string(not(containsString("00123456"))))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data").path("accountId").asLong();
    }

    @Test void sameSessionLinksListsAndReadsBalanceAndOrdersAcrossTokenRenewal() throws Exception {
        var browser = session(member);
        kis.reply(TOKEN);
        kis.reply(EMPTY);
        var response = mvc.perform(post(API).session(browser).header("X-CSRF-TOKEN", member.csrfToken())
                        .contentType("application/json").content(INPUT))
                .andExpect(status().isCreated()).andReturn().getResponse();
        long id = json.readTree(response.getContentAsByteArray()).path("data").path("accountId").asLong();
        mvc.perform(get(API).session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].accountId").value(id));

        String path = API + "/" + id;
        var other = session(member(true));
        var pending = session(member(false));
        for (String suffix : List.of("/balance", "/orders/today")) {
            mvc.perform(get(path + suffix)).andExpect(status().isUnauthorized());
            mvc.perform(get(path + suffix).session(pending)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
            mvc.perform(get(path + suffix).session(other).param("userId", Long.toString(member.userId())))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        }
        assertEquals(2, kis.requests.size());

        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(TOKEN.replace("sample-token", "renewed"));
        kis.reply(FIRST);
        mvc.perform(get(path + "/balance").session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalAssetsKrw").value(826000))
                .andExpect(jsonPath("$.data.holdings[0].symbol").value("005930"));
        kis.reply(orderPage("00007"));
        mvc.perform(get(path + "/orders/today").session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.history.orders[0].orderNo").value("00007"));
        assertEquals(6, kis.requests.size());
        assertTrue(kis.requests.get(2).contains("Bearer sample-token"));
        for (String request : kis.requests.subList(4, 6)) {
            assertTrue(request.contains("Bearer renewed"));
            assertTrue(request.contains("CANO=00123456"));
        }
    }

    @Test void consentedUsersWithoutAccountsReadServerQuotesAndShareExchangeDates() throws Exception {
        var url = "/api/stocks/0001A0/market-calendar?venue=KRX";
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        mvc.perform(get(url).session(session(member(false)))).andExpect(status().isForbidden());
        kis.reset();
        var today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        kis.reply("""
                {"rt_cd":"0","output":[{"bass_dt":"%s","opnd_yn":"N","bzdy_yn":"Y"}]}
                """.formatted(today.format(DateTimeFormatter.BASIC_ISO_DATE)));
        for (int i=0; i<2; i++)
            mvc.perform(get(url).session(session(member))).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control","no-store"))
                    .andExpect(jsonPath("$.data.date").value(today.toString()))
                    .andExpect(jsonPath("$.data.openDay").value(false));
        mvc.perform(get(url).session(session(member(true)))).andExpect(status().isOk());
        assertEquals(1,kis.requests.size());
        assertTrue(kis.requests.getFirst().contains("chk-holiday"));
        kis.reply("""
                {"rt_cd":"0","output1":{"aspr_acpt_hour":"100000","new_mkop_cls_code":"21"},
                "output2":{"stck_shrn_iscd":"0001A0"}}
                """);
        mvc.perform(get("/api/stocks/0001A0/market-status?venue=KRX").session(session(member)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.phase").value("CLOSING"));
        assertTrue(kis.requests.getLast().contains("FID_INPUT_ISCD=0001A0"));
        assertTrue(kis.requests.getLast().contains("Bearer market-token"));
    }

    @Test void sessionConsentCsrfAndInputAreRequiredBeforeKis() throws Exception {
        mvc.perform(get(API).param("userId", "1")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(get(API).session(session(member(false)))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
        mvc.perform(post(API).session(session(member)).contentType("application/json").content(INPUT))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(connect(INPUT.replace("REAL", "MOCK"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(connect(INPUT.replace("00123456", "1"))).andExpect(status().isBadRequest());
        mvc.perform(get(API).session(session(member))).andExpect(jsonPath("$.data").isEmpty());
        assertTrue(kis.requests.isEmpty());
    }

    @Test void correctedAccountReusesTokenButVerifiesAgainBeforeSaving() throws Exception {
        kis.reply(TOKEN);
        kis.reply("{\"rt_cd\":\"1\",\"msg_cd\":\"APBK1234\"}");
        mvc.perform(connect(INPUT.replace("00123456", "00123457"))).andExpect(status().isBadGateway());
        assertTrue(accounts.list(member.userId()).isEmpty());
        assertTrue(tokens.dueAccounts().isEmpty());
        kis.reply(EMPTY);
        mvc.perform(connect(INPUT)).andExpect(status().isCreated());
        long id = accounts.list(member.userId()).getFirst().accountId();
        kis.reply(EMPTY);
        mvc.perform(get(API + "/" + id + "/balance").session(session(member))).andExpect(status().isOk());
        assertEquals(4, kis.requests.size());
        assertTrue(kis.requests.get(1).contains("CANO=00123457"));
        for (var request : kis.requests.subList(2, 4)) {
            assertTrue(request.contains("CANO=00123456"));
            assertTrue(request.contains("Bearer sample-token"));
        }
    }

    @Test void reconnectWithColdCachePromotesTokenForFollowingRead() throws Exception {
        long id = link();
        tokens.evict(id);
        kis.reset();
        kis.reply(TOKEN.replace("sample-token", "reconnected"));
        kis.reply(EMPTY);
        mvc.perform(connect(INPUT)).andExpect(status().isOk());
        kis.reply(EMPTY);
        mvc.perform(get(API + "/" + id + "/balance").session(session(member))).andExpect(status().isOk());
        assertEquals(3, kis.requests.size());
        assertTrue(kis.requests.getLast().contains("Bearer reconnected"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"fixture-key", "next-key"})
    void reconnectReplacesCredentialsAndUsesVerifiedTokenOnlyAfterSuccess(String appKey) throws Exception {
        long id = link();
        String path = API + "/" + id + "/balance";
        String changed = INPUT.replace("fixture-key", appKey).replace("fixture-secret", "next-secret");
        kis.reset();
        kis.reply(TOKEN.replace("sample-token", "next-token"));
        kis.reply(EMPTY);
        mvc.perform(connect(changed)).andExpect(status().isOk()).andExpect(jsonPath("$.data.accountId").value(id));
        kis.reply(EMPTY);
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk());
        assertEquals(3, kis.requests.size());
        assertTrue(kis.requests.getLast().contains("Bearer next-token"));

        // 이전 자격 증명으로 재연결하면 토큰을 새로 요청해야 한다. 검증 실패 시 기존 연결을 유지한다.
        kis.reset();
        kis.reply(TOKEN);
        kis.reply(403, "{}", "");
        mvc.perform(connect(INPUT)).andExpect(status().isForbidden());
        assertTrue(kis.requests.getFirst().startsWith("POST /oauth2/tokenP"));
        kis.reply(EMPTY);
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk());
        assertTrue(kis.requests.getLast().contains("Bearer next-token"));
        tokens.evict(id);
        kis.reply(TOKEN);
        kis.reply(EMPTY);
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk());
        assertTrue(kis.requests.get(3).contains(appKey));
        assertTrue(kis.requests.get(3).contains("next-secret"));
        assertEquals(1, accounts.list(member.userId()).size());
    }

    @Test void encryptsAndReusesAccountAndCombinesAllPages() throws Exception {
        long id = link();
        assertTrue(kis.requests.getFirst().contains("POST /oauth2/tokenP"));
        assertTrue(kis.requests.get(1).contains("CANO=00123456&ACNT_PRDT_CD=01"));
        assertTrue(kis.requests.get(1).contains("TTTC8434R"));
        assertEquals(Boolean.FALSE, db.queryForObject("SELECT is_mock FROM broker_accounts WHERE id = ?",
                Boolean.class, id));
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
        kis.reply(200, FIRST
                .replace("\"pchs_amt_smtl_amt\":\"700001.10\"", "\"pchs_amt_smtl_amt\":\"750001.10\"")
                .replace("\"evlu_amt_smtl_amt\":\"735000\"", "\"evlu_amt_smtl_amt\":\"785000\""), "F");
        kis.reply(200, """
                {"rt_cd":"0","output1":[{"pdno":"000660","prdt_name":"SK하이닉스","hldg_qty":"1",
                "pchs_avg_pric":"50000","pchs_amt":"50000","prpr":"50000","fltt_rt":"0",
                "evlu_amt":"50000","evlu_pfls_amt":"0","evlu_pfls_rt":"0"}]}
                """, "E");
        mvc.perform(get(API + "/" + id + "/balance").session(session(member)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.depositKrw").value(99000))
                .andExpect(jsonPath("$.data.environment").value("REAL"))
                .andExpect(jsonPath("$.data.d2EstimatedDepositKrw").value(91000))
                .andExpect(jsonPath("$.data.totalAssetsKrw").value(826000))
                .andExpect(jsonPath("$.data.netAssetsKrw").value(806000))
                .andExpect(jsonPath("$.data.totalPurchaseAmountKrw").value(750001.10))
                .andExpect(jsonPath("$.data.holdingsValueKrw").value(785000))
                .andExpect(jsonPath("$.data.evaluationPnlKrw").value(34998.90))
                .andExpect(jsonPath("$.data.holdings[0].evaluationAmountKrw").value(735000))
                .andExpect(jsonPath("$.data.holdings[0].weightPct").value(88.98))
                .andExpect(jsonPath("$.data.holdings.length()").value(2))
                .andExpect(jsonPath("$.data.holdings[0].purchaseAmountKrw").value(700001.10))
                .andExpect(jsonPath("$.data.holdings[1].purchaseAmountKrw").value(50000))
                .andExpect(jsonPath("$.data.holdings[0].quantity").value(10))
                .andExpect(jsonPath("$.data.holdings[0].symbol").value("005930"))
                .andExpect(jsonPath("$.data.holdings[0].averagePriceKrw").value(70000.11));
        assertEquals(6, kis.requests.size());
        assertTrue(kis.requests.getLast().contains("CTX_AREA_FK100=key%20&CTX_AREA_NK100=next%2B1"));
        assertTrue(kis.requests.getLast().contains("TTTC8434R N Bearer sample-token"));
    }

    @Test void d2EstimatePreservesNegativeBalanceAndRejectsMissingOrMalformedData() throws Exception {
        long id = link();
        kis.reset();
        String path = API + "/" + id + "/balance";
        kis.reply("""
                {"rt_cd":"0","output1":[],"output2":[{"dnca_tot_amt":"123456","prvs_rcdl_excc_amt":"-1500",
                "tot_evlu_amt":"-1500","nass_amt":"-1600","pchs_amt_smtl_amt":"0",
                "evlu_amt_smtl_amt":"0","evlu_pfls_smtl_amt":"0"}]}
                """);
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.depositKrw").value(123456))
                .andExpect(jsonPath("$.data.netAssetsKrw").value(-1600))
                .andExpect(jsonPath("$.data.totalPurchaseAmountKrw").value(0))
                .andExpect(jsonPath("$.data.d2EstimatedDepositKrw").value(-1500));
        for (String bad : List.of(EMPTY.replace("prvs_rcdl_excc_amt", "nxdy_excc_amt"),
                EMPTY.replace("\"prvs_rcdl_excc_amt\":\"0\"", "\"prvs_rcdl_excc_amt\":\"invalid\""))) {
            kis.reply(bad);
            mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("BAD_GATEWAY"))
                    .andExpect(jsonPath("$.data").doesNotExist());
        }
        assertEquals(3, kis.requests.size());
    }

    @Test void nonPositiveAssetsHaveNoWeightAndMissingValuationFails() throws Exception {
        String path = API + "/" + link() + "/balance";
        kis.reply(FIRST.replace("826000", "0").replace("806000", "0"));
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalAssetsKrw").value(0))
                .andExpect(jsonPath("$.data.netAssetsKrw").value(0))
                .andExpect(jsonPath("$.data.holdings[0].weightPct").value(nullValue()));
        for (String field : List.of("tot_evlu_amt", "evlu_amt_smtl_amt", "evlu_pfls_smtl_amt", "evlu_amt")) {
            kis.reply(FIRST.replace("\"" + field + "\"", "\"missing\""));
            mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.data").doesNotExist());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\"nass_amt\":null,", "\"nass_amt\":\"   \","})
    void absentNetAssetsPreserveTotalAssets(String field) throws Exception {
        String path = API + "/" + link() + "/balance";
        kis.reply(FIRST.replace("\"nass_amt\":\"806000\",", field));
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalAssetsKrw").value(826000))
                .andExpect(jsonPath("$.data.netAssetsKrw").hasJsonPath())
                .andExpect(jsonPath("$.data.netAssetsKrw").value(nullValue()));
    }

    @Test void rejectsMalformedNetAssets() throws Exception {
        String path = API + "/" + link() + "/balance";
        kis.reply(FIRST.replace("806000", "invalid"));
        mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("BAD_GATEWAY"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tot_evlu_amt", "pchs_amt_smtl_amt", "pchs_amt"})
    void missingOrMalformedTotalAssetsAndPurchaseAmountsFail(String field) throws Exception {
        String path = API + "/" + link() + "/balance";
        String key = "\"" + field + "\":";
        for (String bad : List.of(FIRST.replace(key, "\"missing\":"), FIRST.replace(key + "\"", key + "\"invalid"))) {
            kis.reply(bad);
            mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("BAD_GATEWAY"))
                    .andExpect(jsonPath("$.data").doesNotExist());
        }
    }

    private String orderPage(String number) {
        String today = LocalDate.now(ZoneId.of("Asia/Seoul")).format(DateTimeFormatter.BASIC_ISO_DATE);
        return """
                {"rt_cd":"0","output1":[{"ord_dt":"%s","ord_tmd":"093005","odno":"%s","orgn_odno":"0000000000",
                "pdno":"005930","prdt_name":"삼성전자","ord_dvsn_name":"지정가","sll_buy_dvsn_cd":"02",
                "ord_qty":"10","ord_unpr":"70000","tot_ccld_qty":"3","rmn_qty":"7","cncl_yn":"N",
                "cnc_cfrm_qty":"0","rjct_qty":"0","tot_ccld_amt":"210000","ctac_tlno":"private-fixture"}],
                "ctx_area_fk100":"fk ","ctx_area_nk100":"page+2"}
                """.formatted(today, number);
    }

    @Test void todayOrdersExposeOutsideRoutesWithoutInventingLocalIds() throws Exception {
        String path = API + "/" + link() + "/orders/today";
        kis.reset();
        String row = "$.data.history.orders[0]";
        for (String venue : java.util.List.of("SOR","NXT","KRX")) {
            kis.reply(200,orderPage("0000000007").replace("\"pdno\"", "\"ord_gno_brno\":\"00012\","
                    + "\"excg_id_dvsn_cd\":\""+venue+"\",\"ord_dvsn_cd\":\"00\",\"pdno\""),"E");
            mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                    .andExpect(jsonPath(row+".venue").value(venue))
                    .andExpect(jsonPath(row+".cancelable").value(true))
                    .andExpect(jsonPath(row+".branch").doesNotExist())
                    .andExpect(jsonPath(row+".division").doesNotExist())
                    .andExpect(jsonPath(row+".clientOrderId").doesNotExist());
        }
    }

    @Test void todayOrdersReadNxtBlankFlagAndRejectDisagreeingCancelCounts() throws Exception {
        String path = API + "/" + link() + "/orders/today";
        kis.reset();
        String page = orderPage("00007").replace("cnc_cfrm_qty", "cncl_cfrm_qty")
                .replace("\"cncl_yn\":\"N\"", "\"cncl_yn\":\"\"")
                .replace("\"tot_ccld_qty\":\"3\"", "\"tot_ccld_qty\":\"10\"")
                .replace("\"rmn_qty\":\"7\"", "\"rmn_qty\":\"0\"");
        kis.reply(200, page, "E");
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.history.orders[0].status").value("FILLED"))
                .andExpect(jsonPath("$.data.history.orders[0].cancelledQuantity").value(0));
        kis.reply(200, page.replace("\"cncl_cfrm_qty\"", "\"cnc_cfrm_qty\":\"1\",\"cncl_cfrm_qty\""), "E");
        mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway());
    }

    @Test void todayOrdersUseKoreanDateAllMarketsAndReadAcrossPages() throws Exception {
        String path = API + "/" + link() + "/orders/today";
        kis.reset();
        String first = orderPage("00007").replace("\"pdno\"", "\"excg_id_dvsn_cd\":\" KRX \",\"pdno\"");
        String second = orderPage("00006").replace("\"pdno\"", "\"excg_id_dvsn_cd\":\"NXT\",\"pdno\"")
                .replace("\"02\"", "\"01\"").replace("\"rmn_qty\":\"7\"", "\"rmn_qty\":\"0\"")
                .replace("\"cncl_yn\":\"N\"", "\"cncl_yn\":\"Y\"")
                .replace("\"cnc_cfrm_qty\":\"0\"", "\"cnc_cfrm_qty\":\"7\"");
        kis.reply(200, first, "F");
        kis.reply(200, second, "E");
        var date = LocalDate.now(ZoneId.of("Asia/Seoul"));
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.environment").value("REAL"))
                .andExpect(jsonPath("$.data.history.date").value(date.toString()))
                .andExpect(jsonPath("$.data.history.orders.length()").value(2))
                .andExpect(jsonPath("$.data.history.orders[0].venue").value("KRX"))
                .andExpect(jsonPath("$.data.history.orders[1].venue").value("NXT"))
                .andExpect(jsonPath("$.data.history.orders[0].orderNo").value("00007"))
                .andExpect(jsonPath("$.data.history.orders[0].orderedAt").value(date + "T09:30:05+09:00"))
                .andExpect(jsonPath("$.data.history.orders[0].status").value("PARTIALLY_FILLED"))
                .andExpect(jsonPath("$.data.history.orders[0].unfilledAmountKrw").value(490000))
                .andExpect(jsonPath("$.data.history.orders[0].side").value("BUY"))
                .andExpect(jsonPath("$.data.history.orders[1].status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.history.orders[1].unfilledAmountKrw").value(0))
                .andExpect(jsonPath("$.data.history.orders[1].side").value("SELL"))
                .andExpect(jsonPath("$.data.history.orders[1].filledQuantity").value(3))
                .andExpect(jsonPath("$.data.history.orders[1].cancelledQuantity").value(7))
                .andExpect(content().string(not(containsString("private-fixture"))));
        String day = date.format(DateTimeFormatter.BASIC_ISO_DATE);
        assertEquals(2, kis.requests.size());
        for (String r : kis.requests) {
            assertTrue(r.startsWith("GET /uapi/domestic-stock/v1/trading/inquire-daily-ccld?"));
            assertTrue(r.contains("INQR_STRT_DT=" + day + "&INQR_END_DT=" + day));
            assertTrue(r.contains("SLL_BUY_DVSN_CD=00&CCLD_DVSN=00"));
            assertTrue(r.contains("EXCG_ID_DVSN_CD=ALL"));
        }
        assertTrue(kis.requests.getLast().contains("CTX_AREA_FK100=fk%20&CTX_AREA_NK100=page%2B2 TTTC0081R N"));
    }

    @Test void distinguishesOriginalAndFollowUpWithoutRequiringDisplayLabels() throws Exception {
        String path = API + "/" + link() + "/orders/today";
        String original = orderPage("00007").replace("\"rmn_qty\":\"7\"", "\"rmn_qty\":\"0\"")
                .replace("\"cncl_yn\":\"N\"", "\"cncl_yn\":\"Y\"")
                .replace("\"prdt_name\":\"삼성전자\",", "").replace("\"지정가\"", "\" \"");
        String followUp = original.replace("\"pdno\"", "\"excg_id_dvsn_cd\":\"UNKNOWN\",\"pdno\"")
                .replace("\"odno\":\"00007\"", "\"odno\":\"00008\"")
                .replace("\"orgn_odno\":\"0000000000\"", "\"orgn_odno\":\"00007\"")
                .replace("\"ord_dvsn_name\":\" \"", "\"ord_dvsn_name\":null");
        kis.reply(200, original, "F");
        kis.reply(200, followUp, "E");
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.history.orders[0].venue").value(nullValue()))
                .andExpect(jsonPath("$.data.history.orders[1].venue").value(nullValue()))
                .andExpect(jsonPath("$.data.history.orders[0].orderRole").value("ORIGINAL"))
                .andExpect(jsonPath("$.data.history.orders[0].status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.history.orders[0].name").value(nullValue()))
                .andExpect(jsonPath("$.data.history.orders[0].orderType").value(nullValue()))
                .andExpect(jsonPath("$.data.history.orders[1].orderRole").value("AMEND_OR_CANCEL"))
                .andExpect(jsonPath("$.data.history.orders[1].originalOrderNo").value("00007"))
                .andExpect(jsonPath("$.data.history.orders[1].orderType").value(nullValue()));
    }

    @Test void orderWithNoQuotedUnitPriceDoesNotReportZeroForOpenShares() throws Exception {
        String path = API + "/" + link() + "/orders/today";
        kis.reply(orderPage("00008").replace("지정가", "시장가").replace("70000", "0"));
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.history.orders[0].unfilledAmountKrw").hasJsonPath())
                .andExpect(jsonPath("$.data.history.orders[0].unfilledAmountKrw").value(nullValue()));
    }

    @Test void orderStatesAndExpiredTokenRestartPreserveOnlyCompleteHistory() throws Exception {
        String path = API + "/" + link() + "/orders/today";
        kis.reset();
        String pending = orderPage("00004").replace("\"tot_ccld_qty\":\"3\"", "\"tot_ccld_qty\":\"0\"")
                .replace("\"rmn_qty\":\"7\"", "\"rmn_qty\":\"10\"").replace("210000", "0");
        String filled = orderPage("00003").replace("\"tot_ccld_qty\":\"3\"", "\"tot_ccld_qty\":\"10\"")
                .replace("\"rmn_qty\":\"7\"", "\"rmn_qty\":\"0\"").replace("210000", "700000")
                .replace("page+2", "page+3");
        String rejected = pending.replace("00004", "00002").replace("\"rmn_qty\":\"10\"", "\"rmn_qty\":\"0\"")
                .replace("\"rjct_qty\":\"0\"", "\"rjct_qty\":\"10\"");
        kis.reply(200, orderPage("99999"), "F");
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(TOKEN.replace("sample-token", "renewed"));
        kis.reply(200, pending, "F");
        kis.reply(200, filled, "M");
        kis.reply(200, rejected, "E");
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.history.orders.length()").value(3))
                .andExpect(jsonPath("$.data.history.orders[0].status").value("PENDING"))
                .andExpect(jsonPath("$.data.history.orders[1].status").value("FILLED"))
                .andExpect(jsonPath("$.data.history.orders[0].unfilledAmountKrw").value(700000))
                .andExpect(jsonPath("$.data.history.orders[1].unfilledAmountKrw").value(0))
                .andExpect(jsonPath("$.data.history.orders[2].unfilledAmountKrw").value(0))
                .andExpect(jsonPath("$.data.history.orders[2].status").value("REJECTED"))
                .andExpect(jsonPath("$.data.history.orders[0].orderNo").value("00004"));
        assertTrue(kis.requests.get(3).contains("CTX_AREA_FK100=&CTX_AREA_NK100="));
        assertTrue(kis.requests.get(3).contains("Bearer renewed"));
    }

    @Test void historyLinksIdenticalOrdersOnlyByVerifiedReceipt() throws Exception {
        long account = link();
        String path = API + "/" + account + "/orders/today";
        var day = LocalDate.now(ZoneId.of("Asia/Seoul"));
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var client = UUID.randomUUID();
        var client2 = UUID.randomUUID();
        String insert = """
                INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,
                        quantity,limit_price,created_at,created_submicro,state,broker_branch,broker_order_no)
                VALUES (?,?,?,?,?,'005930','BUY',10,70000,now(),0,'OPEN','00012',?)
                """;
        try {
            db.update(insert, first, member.userId(), account, client, day, "0000000007");
            db.update(insert, second, member.userId(), account, client2, day, "0000000008");
            String a = orderPage("0000000007")
                    .replace("\"pdno\"", "\"ord_gno_brno\":\"00012\",\"excg_id_dvsn_cd\":\"KRX\",\"pdno\"")
                    .replace("\"tot_ccld_qty\":\"3\"", "\"tot_ccld_qty\":\"0\"")
                    .replace("\"rmn_qty\":\"7\"", "\"rmn_qty\":\"10\"")
                    .replace("\"210000\"", "\"0\"");
            String b = a.replace("0000000007", "0000000008");
            String row = "$.data.history.orders[0]";
            kis.reply(200, b, "F");
            kis.reply(200, a, "E");
            mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                    .andExpect(jsonPath(row+".orderId").value(second.toString()))
                    .andExpect(jsonPath(row+".clientOrderId").value(client2.toString()))
                    .andExpect(jsonPath(row+".cancelable").value(true))
                    .andExpect(jsonPath(row+".branch").doesNotExist())
                    .andExpect(jsonPath("$.data.history.orders[1].orderId").value(first.toString()))
                    .andExpect(jsonPath("$.data.history.orders[1].clientOrderId").value(client.toString()));
            for (String external : List.of(a.replace("00012", "00013"), a.replace("ord_gno_brno", "missing"),
                    a.replace("0000000007", "0000000009"), a.replace("KRX", "NXT"),
                    a.replace("KRX", ""), a.replace("005930", "010140"), a.replace("70000", "71000"))) {
                kis.reply(200, external, "E");
                mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                        .andExpect(jsonPath(row+".orderId").doesNotExist())
                        .andExpect(jsonPath(row+".clientOrderId").doesNotExist())
                        .andExpect(jsonPath(row+".cancelable").value(false));
            }
            db.update("UPDATE live_orders SET venue='NXT' WHERE id=?", first);
            kis.reply(200, a.replace("KRX","NXT"), "E");
            mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                    .andExpect(jsonPath(row+".orderId").value(first.toString()))
                    .andExpect(jsonPath(row+".cancelable").value(false));
            db.update("UPDATE live_orders SET state='FILLED' WHERE id=?", second);
            kis.reply(200, b, "E");
            mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                    .andExpect(jsonPath(row+".cancelable").value(false));
        } finally {
            db.update("DELETE FROM live_orders WHERE id IN (?,?)", first, second);
        }
    }

    @Test void historySupportsEmptyAndRejectsIncompleteOrWrongDayResponses() throws Exception {
        String path = API + "/" + link() + "/orders/today";
        kis.reply("{\"rt_cd\":\"0\",\"output1\":[]}");
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.history.orders").isEmpty());
        String page = orderPage("00007");
        for (String bad : List.of(page.replace("093005", "256199"), page.replace("ord_dt", "wrong_day"),
                page.replace("\"00007\"", "\"\""), page.replace("\"ord_qty\":\"10\"", "\"ord_qty\":\"0\""),
                page.replace("\"ord_qty\":\"10\"", "\"ord_qty\":\"1.2\""), "{\"rt_cd\":\"0\"}")) {
            kis.reply(bad);
            mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.data").doesNotExist());
        }
        kis.reply(200, page, "F");
        kis.reply(200, orderPage("00006"), "M");
        mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway());
        kis.reply(200, page, "F");
        kis.reply(200, page, "E");
        mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway());
        kis.reply(200, page, "F");
        kis.reply(504, "", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    private MockHttpServletRequestBuilder simulation(long id, String body) {
        return post(API + "/" + id + "/portfolio/simulations").session(session(member))
                .header("X-CSRF-TOKEN", member.csrfToken()).contentType("application/json").content(body);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void portfolioCombinesTheCurrentCatalogAndOneBalancePerRequest() throws Exception {
        for (String table : List.of("sectors", "stocks", "etf_profiles"))
            db.execute("CREATE TEMP TABLE " + table + " (LIKE " + table + " INCLUDING ALL) ON COMMIT DROP");
        db.update("INSERT INTO sectors(code, name) VALUES ('SEMICONDUCTOR', '반도체')");
        db.update("""
                INSERT INTO stocks(market, symbol, isin, name, stock_type, sector_id, sector_source_symbol,
                    sector_basis, sector_as_of)
                SELECT 'KOSPI', '005930', 'KR7005930003', '삼성전자', 'COMMON', id, '005930', 'KRX', date '2026-12-21'
                FROM sectors WHERE code = 'SEMICONDUCTOR'
                """);
        long id = link();
        kis.reset();
        kis.reply(FIRST);
        mvc.perform(get(API + "/" + id + "/portfolio").session(session(member)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.accountId").value(id))
                .andExpect(jsonPath("$.data.environment").value("REAL"))
                .andExpect(jsonPath("$.data.cashBasis").value("D2_ESTIMATED_DEPOSIT"))
                .andExpect(jsonPath("$.data.before.cashKrw").value(91000))
                .andExpect(jsonPath("$.data.before.cashWeightPct").value(11.02))
                .andExpect(jsonPath("$.data.before.positions[0].weightPct").value(88.98))
                .andExpect(jsonPath("$.data.before.positions[0].sectorAsOf").value("2026-12-21"))
                .andExpect(jsonPath("$.data.before.positions[0].quoteAsOf").value(nullValue()))
                .andExpect(jsonPath("$.data.before.sectors[0].sectorName").value("반도체"))
                .andExpect(jsonPath("$.data.before.sectors[0].exceedsLimit").value(nullValue()))
                .andExpect(jsonPath("$.data.scenarios").isEmpty());

        kis.reply(FIRST);
        mvc.perform(simulation(id, """
                {"sectorLimitPct":90,"scenarios":[
                    {"changes":[{"symbol":"005930","delta":2}]},
                    {"changes":[{"symbol":"005930","delta":1}]},
                    {"changes":[{"symbol":"000660","delta":2}]}]}
                """)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.fetchedAt").isString())
                .andExpect(jsonPath("$.data.status").value("OK"))
                .andExpect(jsonPath("$.data.before.sectors[0].exceedsLimit").value(false))
                .andExpect(jsonPath("$.data.scenarios[0].status").value("INSUFFICIENT_CASH"))
                .andExpect(jsonPath("$.data.scenarios[0].after").value(nullValue()))
                .andExpect(jsonPath("$.data.scenarios[1].purchaseAmountKrw").value(73500))
                .andExpect(jsonPath("$.data.scenarios[1].after.positions[0].quantity").value(11))
                .andExpect(jsonPath("$.data.scenarios[1].after.cashKrw").value(17500))
                .andExpect(jsonPath("$.data.scenarios[1].after.sectors[0].weightPct").value(97.88))
                .andExpect(jsonPath("$.data.scenarios[1].after.sectors[0].exceedsLimit").value(true))
                .andExpect(jsonPath("$.data.scenarios[2].status").value("NOT_HELD"));
        kis.reply(FIRST.replace("\"91000\"", "\"90000\""));
        mvc.perform(simulation(id, """
                {"changes":[{"symbol":"005930","delta":1}]}
                """)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.before.unreconciledAmountKrw").value(1000))
                .andExpect(jsonPath("$.data.scenarios[0].after.unreconciledAmountKrw").value(1000))
                .andExpect(jsonPath("$.data.scenarios[0].after.totalAssetsKrw").value(826000));
        assertEquals(3, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ") && r.contains("/inquire-balance?")));
    }

    @Test void portfolioRequiresConsentOwnershipAndCsrfBeforeCallingKis() throws Exception {
        long id = link();
        String path = API + "/" + id + "/portfolio";
        String body = "{\"changes\":[{\"symbol\":\"005930\",\"delta\":1}]}";
        kis.reset();
        mvc.perform(get(path)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(get(path).session(session(member(false)))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
        mvc.perform(post(path + "/simulations").session(session(member)).contentType("application/json").content(body))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        var other = member(true);
        mvc.perform(post(path + "/simulations").session(session(other)).header("X-CSRF-TOKEN", other.csrfToken())
                        .contentType("application/json").content(body).param("userId", Long.toString(member.userId())))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        accounts.disconnect(member.userId(), id);
        mvc.perform(simulation(id, body)).andExpect(status().isNotFound());
        mvc.perform(get(path).session(session(member))).andExpect(status().isNotFound());
        assertTrue(kis.requests.isEmpty());
    }

    @Test void portfolioRejectsMalformedOrDuplicateChangesBeforeCallingKis() throws Exception {
        long id = link();
        kis.reset();
        String item = "{\"symbol\":\"005930\",\"delta\":1}";
        String scenario = "{\"changes\":[" + item + "]}";
        for (String body : List.of("{}", "{\"scenarios\":[]}", "{\"changes\":[null]}", "{\"changes\":[]}",
                "{\"scenarios\":[" + String.join(",", Collections.nCopies(11, scenario)) + "]}",
                "{\"changes\":[" + String.join(",", Collections.nCopies(101, item)) + "]}",
                "{\"scenarios\":[null]}", "{\"changes\":[{\"symbol\":\"005930\"}]}",
                "{\"changes\":[" + item + "," + item + "]}",
                "{\"changes\":[" + item + "],\"scenarios\":[]}",
                "{\"changes\":[" + item + "],\"sectorLimitPct\":101}",
                "{\"changes\":[{\"symbol\":\"abc\",\"delta\":1}]}",
                "{\"changes\":[{\"symbol\":\"005930\",\"delta\":-1}]}",
                "{\"changes\":[{\"symbol\":\"005930\",\"delta\":0.5}]}",
                "{\"changes\":[{\"symbol\":\"005930\",\"delta\":9223372036854775808}]}")) {
            mvc.perform(simulation(id, body)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
        mvc.perform(get(API + "/" + id + "/portfolio?sectorLimitPct=-1").session(session(member)))
                .andExpect(status().isBadRequest());
        assertTrue(kis.requests.isEmpty());
    }

    @Test void portfolioKeepsAnEmptyAccountDistinctFromAnUpstreamFailure() throws Exception {
        String path = API + "/" + link() + "/portfolio";
        kis.reply(EMPTY);
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NON_POSITIVE_ASSETS"))
                .andExpect(jsonPath("$.data.before.cashWeightPct").value(nullValue()))
                .andExpect(jsonPath("$.data.before.positions").isEmpty())
                .andExpect(jsonPath("$.data.before.sectors").isEmpty());
        kis.reply(FIRST.replace("tot_evlu_amt", "missing"));
        mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("BAD_GATEWAY")).andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test void targetAverageUsesOnlyTheOwnedBalanceAndNeverSendsAnOrder() throws Exception {
        long id = link();
        String path = API + "/" + id + "/target-average";
        var browser = session(member);
        kis.reset();
        kis.reply(FIRST.replace("70000.11", "100000").replace("700001.10", "1000000"));
        mvc.perform(get(path).session(browser).param("symbol", "005930").param("targetAveragePriceKrw", "90000")
                        .param("assumedPriceKrw", "80000").param("quantity", "999").param("averagePriceKrw", "1"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.accountId").value(id))
                .andExpect(jsonPath("$.data.environment").value("REAL"))
                .andExpect(jsonPath("$.data.fetchedAt").isString())
                .andExpect(jsonPath("$.data.symbol").value("005930"))
                .andExpect(jsonPath("$.data.currentQuantity").value(10))
                .andExpect(jsonPath("$.data.currentAveragePriceKrw").value(100000))
                .andExpect(jsonPath("$.data.targetAveragePriceKrw").value(90000))
                .andExpect(jsonPath("$.data.assumedPriceKrw").value(80000))
                .andExpect(jsonPath("$.data.priceSource").value("USER_INPUT"))
                .andExpect(jsonPath("$.data.status").value("POSSIBLE"))
                .andExpect(jsonPath("$.data.requiredQuantity").value(10))
                .andExpect(jsonPath("$.data.requiredAmountKrw").value(800000))
                .andExpect(jsonPath("$.data.projectedAveragePriceKrw").value(90000))
                .andExpect(jsonPath("$.data.costsIncluded").value(false));
        kis.reply(FIRST.replace("005930", "0001A0"));
        mvc.perform(get(path).session(browser).param("symbol", "0001A0").param("targetAveragePriceKrw", "70000.10"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("UNREACHABLE"))
                .andExpect(jsonPath("$.data.assumedPriceKrw").value(73500))
                .andExpect(jsonPath("$.data.priceSource").value("BALANCE"))
                .andExpect(jsonPath("$.data.requiredQuantity").value(nullValue()))
                .andExpect(jsonPath("$.data.requiredAmountKrw").value(nullValue()))
                .andExpect(jsonPath("$.data.projectedAveragePriceKrw").value(nullValue()));
        assertEquals(2, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ") && r.contains("/inquire-balance?")));
    }

    @Test void targetAverageHandlesUnavailablePricesMissingHoldingsAndUpstreamErrors() throws Exception {
        String path = API + "/" + link() + "/target-average?symbol=005930&targetAveragePriceKrw=60000";
        var browser = session(member);
        String noPrice = FIRST.replace("\"prpr\":\"73500\"", "\"prpr\":\"0\"");
        kis.reply(noPrice);
        mvc.perform(get(path).session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PRICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.data.assumedPriceKrw").value(nullValue()))
                .andExpect(jsonPath("$.data.requiredQuantity").value(nullValue()));
        kis.reply(noPrice);
        mvc.perform(get(path).param("assumedPriceKrw", "50000").session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("POSSIBLE"))
                .andExpect(jsonPath("$.data.requiredQuantity").value(11));
        kis.reply(EMPTY);
        mvc.perform(get(path).session(browser)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        for (String bad : List.of(FIRST.replace("70000.11", "0"), FIRST.replace("pchs_avg_pric", "missing"))) {
            kis.reply(bad);
            mvc.perform(get(path).session(browser)).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("BAD_GATEWAY")).andExpect(jsonPath("$.data").doesNotExist());
        }
    }

    @Test void targetAverageRejectsInvalidInputsBeforeReadingTheBalance() throws Exception {
        String path = API + "/" + link() + "/target-average";
        var browser = session(member);
        kis.reset();
        mvc.perform(get(path).session(browser).param("symbol", "005930")).andExpect(status().isBadRequest());
        mvc.perform(get(path).session(browser).param("symbol", "bad").param("targetAveragePriceKrw", "90000"))
                .andExpect(status().isBadRequest());
        for (String bad : List.of("", "0", "-1", "NaN", "1e10000000", "12345678901234567", "1.000000001")) {
            mvc.perform(get(path).session(browser).param("symbol", "005930").param("targetAveragePriceKrw", bad))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
        for (String bad : List.of("", "0", "-1", "123.5", "abc")) {
            mvc.perform(get(path).session(browser).param("symbol", "005930").param("targetAveragePriceKrw", "90000")
                            .param("assumedPriceKrw", bad))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
        assertTrue(kis.requests.isEmpty());
    }

    @Test void targetAverageRequiresAnOwnedActiveAccount() throws Exception {
        long id = link();
        String path = API + "/" + id + "/target-average?symbol=005930&targetAveragePriceKrw=90000";
        kis.reset();
        mvc.perform(get(path)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(get(path).session(session(member(false)))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
        mvc.perform(get(path).session(session(member(true))).param("userId", Long.toString(member.userId())))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        accounts.disconnect(member.userId(), id);
        mvc.perform(get(path).session(session(member))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void capacityAndOrderHistoryRequireOwnedActiveAccount() throws Exception {
        long id = link();
        var other = member(true);
        kis.reset();
        for (String suffix : List.of("orders/today", "order-capacity?symbol=005930")) {
            String path = API + "/" + id + "/" + suffix;
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).session(session(member(false)))).andExpect(status().isForbidden());
            mvc.perform(get(path).session(session(other))).andExpect(status().isNotFound());
        }
        String path = API + "/" + id + "/order-capacity";
        mvc.perform(get(path).param("symbol", "bad").session(session(member))).andExpect(status().isBadRequest());
        mvc.perform(get(path).param("symbol", "005930").param("limitPriceKrw", "0").session(session(member)))
                .andExpect(status().isBadRequest());
        assertTrue(kis.requests.isEmpty());
    }

    @Test void alphanumericCodeIsPreservedInBothCapacityRequests() throws Exception {
        String path = API + "/" + link() + "/order-capacity";
        kis.reset();
        kis.reply("{\"rt_cd\":\"0\",\"output\":{\"nrcvb_buy_amt\":\"80000\",\"nrcvb_buy_qty\":\"1\"}}");
        kis.reply("{\"rt_cd\":\"0\",\"output\":{\"pdno\":\"0001A0\",\"ord_psbl_qty\":\"3\"}}");
        mvc.perform(get(path).param("symbol", "0001A0").session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.symbol").value("0001A0"))
                .andExpect(jsonPath("$.data.limitReference").value(nullValue()))
                .andExpect(jsonPath("$.data.buyableQuantity").value(1))
                .andExpect(jsonPath("$.data.sellableQuantity").value(3));
        assertEquals(2, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(request -> request.contains("PDNO=0001A0")));
    }

    @Test void capacityReturnsOnlyCompleteKisValues() throws Exception {
        String path = API + "/" + link() + "/order-capacity?symbol=005930&limitPriceKrw=70000";
        kis.reset();
        String buy = "{\"rt_cd\":\"0\",\"output\":{\"nrcvb_buy_amt\":\"80000\",\"nrcvb_buy_qty\":\"1\"}}";
        kis.reply(buy);
        kis.reply("{\"rt_cd\":\"0\",\"output\":{\"nrcvb_buy_amt\":\"140000\",\"nrcvb_buy_qty\":\"2\"}}");
        kis.reply("{\"rt_cd\":\"0\",\"output\":{\"pdno\":\"005930\",\"ord_psbl_qty\":\"3\"}}");
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.buyableAmountKrw").value(80000))
                .andExpect(jsonPath("$.data.buyableQuantity").value(1))
                .andExpect(jsonPath("$.data.limitReference.limitPriceKrw").value(70000))
                .andExpect(jsonPath("$.data.limitReference.buyableAmountKrw").value(140000))
                .andExpect(jsonPath("$.data.limitReference.buyableQuantity").value(2))
                .andExpect(jsonPath("$.data.sellableQuantity").value(3))
                .andExpect(jsonPath("$.data.environment").value("REAL"));
        assertTrue(kis.requests.getFirst().contains("ORD_UNPR=0&ORD_DVSN=01"));
        assertTrue(kis.requests.get(1).contains("ORD_UNPR=70000&ORD_DVSN=00"));
        kis.reply(buy);
        kis.reply(503, "", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.data").doesNotExist());
        kis.reply(buy);
        kis.reply(buy);
        kis.reply(503, "", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test void accountBoundLegacyPriceReadsUseOnlyTheServerGrant() throws Exception {
        long id = link();
        kis.reset();
        var codes = Map.of(Market.KRX, "J", Market.NXT, "NX", Market.INTEGRATED, "UN");
        for (var market : Market.values()) {
            kis.reply("{\"rt_cd\":\"0\",\"output\":{\"stck_shrn_iscd\":\"005930\",\"stck_prpr\":\"73500\"}}");
            var price = client.executeRead(member.userId(), id, new CurrentPrice(market, "005930"));
            assertEquals(new KisReadRequest.Price(market, "005930", new BigDecimal("73500")), price);
            String request = kis.requests.getLast();
            assertTrue(request.startsWith("GET /uapi/domestic-stock/v1/quotations/inquire-price?"
                    + "FID_COND_MRKT_DIV_CODE=" + codes.get(market) + "&FID_INPUT_ISCD=005930 "));
            assertTrue(request.contains("FHKST01010100"));
            assertTrue(request.contains("Bearer market-token"));
            assertFalse(request.contains("00123456"));
        }
        assertEquals(3, kis.requests.size());
        assertThrows(IllegalArgumentException.class, () -> new CurrentPrice(Market.KRX, "005930&x=y"));
        assertThrows(IllegalArgumentException.class, () -> new CurrentPrice(null, "005930"));
    }

    private static final String QUOTE = """
            {"rt_cd":"0","output":{"stck_shrn_iscd":"005930","stck_bsop_date":"20261224",
             "stck_prpr":"183300","stck_oprc":"182000","stck_hgpr":"184400","stck_lwpr":"181600",
             "acml_vol":"3000000000","w52_hgpr":"374500","w52_hgpr_date":"20260619",
             "w52_hgpr_vrss_prpr_ctrt":"-51.05","w52_lwpr":"110900","w52_lwpr_date":"20251224",
             "w52_lwpr_vrss_prpr_ctrt":"65.28","unrelated":"private-details"}}
            """;

    private static String screeningQuote(String fields) {
        return QUOTE.replace("\"unrelated\"", fields + ",\"unrelated\"");
    }

    @Test void screenUsesOnlyTheOwnedBalanceForChangeAndReturnsAnEmptyAccountWithoutMarketCalls() throws Exception {
        String path = API + "/" + link() + "/holdings/screen";
        kis.reset();
        kis.reply(FIRST);
        mvc.perform(get(path).session(session(member)).param("dayChangePct", "lte:-0.40", "gt:-1"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.quoteSource").value("BALANCE"))
                .andExpect(jsonPath("$.data.balanceFetchedAt").isString())
                .andExpect(jsonPath("$.data.matches[0].symbol").value("005930"))
                .andExpect(jsonPath("$.data.matches[0].dayChangePct").value(-0.4))
                .andExpect(jsonPath("$.data.matches[0].marketCapKrw").value(nullValue()))
                .andExpect(jsonPath("$.data.matches[0].quoteAsOf").value(nullValue()))
                .andExpect(jsonPath("$.data.matches[0].quoteFetchedAt").isString());
        kis.reply(EMPTY);
        mvc.perform(get(path).session(session(member)).param("marketCapKrw", "gt:0"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalHoldings").value(0))
                .andExpect(jsonPath("$.data.matches").isEmpty()).andExpect(jsonPath("$.data.unavailable").isEmpty());
        assertEquals(2, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ") && r.contains("/inquire-balance?")));
    }

    @Test void screenUsesTheSameServerQuoteForAllThreeFiltersAndPreservesQuoteTime() throws Exception {
        String path = API + "/" + link() + "/holdings/screen";
        kis.reset();
        kis.reply(FIRST);
        kis.reply(screeningQuote("""
                "hts_avls":"4600000","prdy_ctrt":"+1.20","acml_tr_pbmn":"32000000000","stck_cntg_hour":"100012"
                """));
        mvc.perform(get(path).session(session(member)).param("marketCapKrw", "gte:460000000000000")
                        .param("dayChangePct", "gte:1.20").param("tradingValueKrw", "gt:30000000000"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.quoteSource").value("KRX"))
                .andExpect(jsonPath("$.data.totalHoldings").value(1))
                .andExpect(jsonPath("$.data.scannedCount").value(1))
                .andExpect(jsonPath("$.data.nextAfterSymbol").value(nullValue()))
                .andExpect(jsonPath("$.data.matches[0].quantity").value(10))
                .andExpect(jsonPath("$.data.matches[0].currentPriceKrw").value(183300))
                .andExpect(jsonPath("$.data.matches[0].marketCapKrw").value(460000000000000L))
                .andExpect(jsonPath("$.data.matches[0].tradingValueKrw").value(32000000000L))
                .andExpect(jsonPath("$.data.matches[0].dayChangePct").value(1.2))
                .andExpect(jsonPath("$.data.matches[0].quoteAsOf").value("2026-12-24T01:00:12Z"))
                .andExpect(jsonPath("$.data.matches[0].quoteFetchedAt").isString())
                .andExpect(content().string(not(containsString("private-details"))));
        assertEquals(2, kis.requests.size());
        assertTrue(kis.requests.getFirst().contains("/inquire-balance?"));
        var quote = kis.requests.getLast();
        assertTrue(quote.startsWith("GET ") && quote.contains("/inquire-price?") && quote.contains("FID_INPUT_ISCD=005930"));
        assertTrue(quote.contains("FID_COND_MRKT_DIV_CODE=J") && quote.contains("Bearer market-token"));
        assertFalse(quote.contains("Bearer sample-token"));
    }

    @Test void screenSeparatesMissingFieldsFromMatchesAcrossBalancePages() throws Exception {
        String path = API + "/" + link() + "/holdings/screen?marketCapKrw=gt:0";
        kis.reset();
        kis.reply(200, FIRST, "F");
        kis.reply(200, FIRST.replace("005930", "0001A0"), "E");
        kis.reply(screeningQuote("\"hts_avls\":\"0\"").replace("005930", "0001A0"));
        kis.reply(screeningQuote("\"hts_avls\":\"4600000\""));
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalHoldings").value(2))
                .andExpect(jsonPath("$.data.matches.length()").value(1))
                .andExpect(jsonPath("$.data.matches[0].symbol").value("005930"))
                .andExpect(jsonPath("$.data.unavailable.length()").value(1))
                .andExpect(jsonPath("$.data.unavailable[0].symbol").value("0001A0"))
                .andExpect(jsonPath("$.data.unavailable[0].missingFields[0]").value("marketCapKrw"));
        assertEquals(4, kis.requests.size());
        assertTrue(kis.requests.get(2).contains("FID_INPUT_ISCD=0001A0"));
        assertTrue(kis.requests.get(3).contains("FID_INPUT_ISCD=005930"));
    }

    @Test void screenDistinguishesReportedZeroFromUnreportedTradingValueAndTime() throws Exception {
        String path = API + "/" + link() + "/holdings/screen?tradingValueKrw=eq:0";
        for (String missing : List.of(QUOTE, screeningQuote("\"acml_tr_pbmn\":\" \""), "{\"rt_cd\":\"0\",\"output\":{}}")) {
            kis.reply(FIRST);
            kis.reply(missing);
            mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.matches").isEmpty())
                    .andExpect(jsonPath("$.data.unavailable[0].symbol").value("005930"))
                    .andExpect(jsonPath("$.data.unavailable[0].missingFields[0]").value("tradingValueKrw"));
        }
        kis.reply(FIRST);
        kis.reply(screeningQuote("\"acml_tr_pbmn\":\"0\"").replace("stck_bsop_date", "missing"));
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.matches[0].tradingValueKrw").value(0))
                .andExpect(jsonPath("$.data.matches[0].quoteAsOf").value(nullValue()))
                .andExpect(jsonPath("$.data.matches[0].quoteFetchedAt").isString())
                .andExpect(jsonPath("$.data.unavailable").isEmpty());
    }

    @Test void screenDoesNotTurnBadMarketDataOrThrottlingIntoAnEmptyResult() throws Exception {
        String path = API + "/" + link() + "/holdings/screen?tradingValueKrw=gt:0";
        for (String malformed : List.of(QUOTE.replace("005930", "000660"), screeningQuote("\"acml_tr_pbmn\":\"-1\""),
                screeningQuote("\"stck_cntg_hour\":\"250000\""), screeningQuote("\"hts_avls\":\"9223372036854775807\""))) {
            kis.reply(FIRST);
            kis.reply(malformed);
            mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("BAD_GATEWAY")).andExpect(jsonPath("$.data").doesNotExist());
        }
        kis.reply(FIRST);
        kis.reply(504, "{}", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value("GATEWAY_TIMEOUT"));
        kis.reply(FIRST);
        kis.reply("{\"rt_cd\":\"1\",\"msg_cd\":\"EGW00133\"}");
        mvc.perform(get(path).session(session(member))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @Test void screenChecksAccessAndAllFiltersBeforeKis() throws Exception {
        long id = link();
        String path = API + "/" + id + "/holdings/screen";
        String valid = path + "?marketCapKrw=gt:0";
        kis.reset();
        mvc.perform(get(valid)).andExpect(status().isUnauthorized());
        mvc.perform(get(valid).session(session(member(false)))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
        mvc.perform(get(valid).session(session(member(true)))).andExpect(status().isNotFound());
        for (String bad : List.of("", "?afterSymbol=005930", "?marketCapKrw=gt:-1", "?tradingValueKrw=eq:3.5",
                "?dayChangePct=", "?dayChangePct=gt:1.001", "?dayChangePct=gte:NaN", "?dayChangePct=bad:0",
                "?marketCapKrw=eq:1&marketCapKrw=lt:2", "?dayChangePct=lt:2&dayChangePct=gte:2",
                "?dayChangePct=lt:2&dayChangePct=lt:1", "?dayChangePct=gt:1&dayChangePct=lt:0",
                "?dayChangePct=gt:1&afterSymbol=bad", "?dayChangePct=gt:1&symbol=000660")) {
            mvc.perform(get(path + bad).session(session(member))).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
        accounts.disconnect(member.userId(), id);
        mvc.perform(get(valid).session(session(member))).andExpect(status().isNotFound());
        assertTrue(kis.requests.isEmpty());
    }

    @Test void detailedQuoteChecksAlphanumericSymbolWithLatestAccountSession() throws Exception {
        long id = link();
        kis.reset();
        var request = new DetailedQuote(Market.KRX, "0001A0");
        kis.reply(QUOTE.replace("005930", "0001A0"));
        assertEquals("0001A0", client.executeRead(member.userId(), id, request).symbol());
        assertTrue(kis.requests.getFirst().contains("FID_INPUT_ISCD=0001A0"));
        kis.reply(QUOTE);
        var error = assertThrows(ResponseStatusException.class,
                () -> client.executeRead(member.userId(), id, request));
        assertEquals(HttpStatus.BAD_GATEWAY, error.getStatusCode());
        assertEquals(2, kis.requests.size());
    }

    @Test void reconnectingPersonalAccountCannotReplaceTheServerQuoteToken() throws Exception {
        long id = link();
        var request = new DetailedQuote(Market.INTEGRATED, "0001A0");
        String reply = QUOTE.replace("005930", "0001A0");
        kis.reply(reply);
        client.executeRead(member.userId(), id, request);
        assertTrue(kis.requests.getLast().contains("Bearer market-token"));

        kis.reset();
        kis.reply(TOKEN.replace("sample-token", "next-token"));
        kis.reply(EMPTY);
        mvc.perform(connect(INPUT.replace("fixture-secret", "next-secret")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.accountId").value(id));
        kis.reply(reply);
        var quote = client.executeRead(member.userId(), id, request);
        assertEquals(Market.INTEGRATED, quote.market());
        assertEquals("0001A0", quote.symbol());
        assertEquals(3, kis.requests.size());
        assertTrue(kis.requests.getLast().contains("Bearer market-token"));
    }

    @Test void detailedQuoteUsesOneAuthenticatedPriceRequestPerMarket() throws Exception {
        long id = link();
        kis.reset();
        var codes = Map.of(Market.KRX, "J", Market.NXT, "NX", Market.INTEGRATED, "UN");
        for (var market : Market.values()) {
            kis.reply(QUOTE);
            var quote = client.executeRead(member.userId(), id, new DetailedQuote(market, "005930"));
            assertEquals(new KisReadRequest.Quote(market, "005930", LocalDate.of(2026, 12, 24),
                    183300, 182000, 184400, 181600, 3000000000L,
                    374500L, LocalDate.of(2026, 6, 19), new BigDecimal("-51.05"),
                    110900L, LocalDate.of(2025, 12, 24), new BigDecimal("65.28")), quote);
            String request = kis.requests.getLast();
            assertTrue(request.startsWith("GET /uapi/domestic-stock/v1/quotations/inquire-price?"
                    + "FID_COND_MRKT_DIV_CODE=" + codes.get(market) + "&FID_INPUT_ISCD=005930 "));
            assertTrue(request.contains("FHKST01010100"));
            assertTrue(request.contains("Bearer market-token"));
            assertFalse(json.writeValueAsString(quote).contains("private-details"));
        }
        assertEquals(3, kis.requests.size());
    }

    @Test void optionalQuoteFieldsPreserveZeroPercentAndReuseRefreshedToken() throws Exception {
        long id = link();
        kis.reset();
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(TOKEN.replace("sample-token", "renewed"));
        kis.reply("""
                {"rt_cd":"0","output":{"stck_shrn_iscd":"005930","stck_prpr":"123",
                 "stck_oprc":"120","stck_hgpr":"123","stck_lwpr":"118","acml_vol":"0",
                 "w52_hgpr":"123","w52_hgpr_date":" ","w52_hgpr_vrss_prpr_ctrt":"0.00",
                 "w52_lwpr":"0","w52_lwpr_date":"00000000","w52_lwpr_vrss_prpr_ctrt":null}}
                """);
        var quote = client.executeRead(member.userId(), id, new DetailedQuote(Market.KRX, "005930"));
        assertNull(quote.tradingDay());
        assertNull(quote.week52HighDate());
        assertEquals(new BigDecimal("0.00"), quote.changeFrom52WeekHighPct());
        assertNull(quote.week52Low());
        assertNull(quote.week52LowDate());
        assertNull(quote.changeFrom52WeekLowPct());
        kis.reply("{\"rt_cd\":\"0\",\"output\":{\"stck_shrn_iscd\":\"005930\",\"stck_prpr\":\"123\"}}");
        var price = client.executeRead(member.userId(), id, new CurrentPrice(Market.KRX, "005930"));
        assertEquals(new BigDecimal("123"), price.currentPriceKrw());
        assertEquals(4, kis.requests.size());
        assertTrue(kis.requests.get(1).startsWith("POST /oauth2/tokenP "));
        assertTrue(kis.requests.get(2).contains("Bearer renewed"));
        assertTrue(kis.requests.get(3).contains("Bearer renewed"));
    }

    @Test void detailedQuoteChecksInputAndOwnershipBeforeCallingKis() throws Exception {
        long id = link();
        kis.reset();
        assertThrows(IllegalArgumentException.class, () -> new DetailedQuote(null, "005930"));
        assertThrows(IllegalArgumentException.class, () -> new DetailedQuote(Market.KRX, "005930&x=y"));
        var request = new DetailedQuote(Market.KRX, "005930");
        var other = member(true);
        var denied = assertThrows(ResponseStatusException.class,
                () -> client.executeRead(other.userId(), id, request));
        assertEquals(HttpStatus.NOT_FOUND, denied.getStatusCode());
        accounts.disconnect(member.userId(), id);
        assertThrows(ResponseStatusException.class, () -> client.executeRead(member.userId(), id, request));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void detailedQuoteDistinguishesMissingPricesFromBrokenOrPartialResponses() throws Exception {
        long id = link();
        kis.reset();
        var request = new DetailedQuote(Market.KRX, "005930");
        for (var body : List.of("{\"rt_cd\":\"0\",\"output\":{}}", QUOTE.replace("183300", "0"))) {
            kis.reply(body);
            var error = assertThrows(ResponseStatusException.class,
                    () -> client.executeRead(member.userId(), id, request));
            assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
        }
        for (var body : List.of(QUOTE.replace("005930", "000660"), QUOTE.replace("183300", "-1"),
                QUOTE.replace("3000000000", "9223372036854775808"), QUOTE.replace("20260619", "20260230"),
                QUOTE.replace("65.28", "NaN"), QUOTE.replace("374500", "1.5"), QUOTE)) {
            kis.reply(200, body, body.equals(QUOTE) ? "M" : "");
            var error = assertThrows(ResponseStatusException.class,
                    () -> client.executeRead(member.userId(), id, request));
            assertEquals(HttpStatus.BAD_GATEWAY, error.getStatusCode());
            assertFalse(error.getMessage().contains("private-details"));
        }
    }

    @Test void rejectsMissingBlankOrMismatchedQuoteSymbolWithoutRetry() throws Exception {
        long id = link();
        var request = new CurrentPrice(Market.KRX, "005930");
        for (String field : List.of("", "\"stck_shrn_iscd\":\"   \",", "\"stck_shrn_iscd\":\"000660\",")) {
            kis.reset();
            kis.reply("{\"rt_cd\":\"0\",\"output\":{" + field + "\"stck_prpr\":\"73500\"}}");
            var error = assertThrows(ResponseStatusException.class,
                    () -> client.executeRead(member.userId(), id, request));
            assertEquals(HttpStatus.BAD_GATEWAY, error.getStatusCode());
            assertEquals(1, kis.requests.size());
            assertTrue(kis.requests.getFirst().contains("FID_INPUT_ISCD=005930"));
            assertTrue(kis.requests.getFirst().contains("Bearer market-token"));
        }
    }

    @Test void domesticCashBuyingPowerAndSellableSharesUseDedicatedReads() throws Exception {
        long id = link();
        kis.reset();
        String buying = """
                {"rt_cd":"0","output":{"nrcvb_buy_amt":"90000","nrcvb_buy_qty":"1",
                "max_buy_amt":"270000","max_buy_qty":"3","ord_psbl_cash":"100000"}}
                """;
        kis.reply(buying);
        var power = client.executeRead(member.userId(), id, new KisReadRequest.BuyableAmount("005930"));
        assertEquals(new KisReadRequest.BuyingPower("005930", new BigDecimal("90000"), 1, null), power);
        String path = "GET /uapi/domestic-stock/v1/trading/inquire-psbl-";
        String account = "?CANO=00123456&ACNT_PRDT_CD=01&PDNO=005930";
        assertTrue(kis.requests.getFirst().startsWith(path + "order" + account
                + "&ORD_UNPR=0&ORD_DVSN=01&CMA_EVLU_AMT_ICLD_YN=N&OVRS_ICLD_YN=N TTTC8908R "));
        kis.reply(buying);
        kis.reply(buying.replace("\"nrcvb_buy_qty\":\"1\"", "\"nrcvb_buy_qty\":\"2\""));
        var limited = client.executeRead(member.userId(), id, new KisReadRequest.BuyableAmount("005930", 72000L));
        assertEquals(1, limited.buyableQuantity());
        assertEquals(2, limited.limitReference().buyableQuantity());
        assertTrue(kis.requests.getLast().contains("&ORD_UNPR=72000&ORD_DVSN=00&"));
        kis.reply("""
                {"rt_cd":"0","output":[{"pdno":"005930","cblc_qty":"10","ord_psbl_qty":"3"}]}
                """);
        var sell = client.executeRead(member.userId(), id, new KisReadRequest.SellableQuantity("005930"));
        assertEquals(new KisReadRequest.SellingPower("005930", 3), sell);
        assertTrue(kis.requests.getLast().startsWith(path + "sell" + account + " TTTC8408R "));
        assertEquals(4, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ") && r.contains("Bearer sample-token")));
    }

    @Test void validZeroCapacityAndTokenRenewalAreSupported() throws Exception {
        long id = link();
        kis.reset();
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(TOKEN.replace("sample-token", "renewed"));
        kis.reply("""
                {"rt_cd":"0","output":{"nrcvb_buy_amt":"0","nrcvb_buy_qty":0}}
                """);
        var buy = client.executeRead(member.userId(), id, new KisReadRequest.BuyableAmount("005930"));
        assertEquals(BigDecimal.ZERO, buy.buyableAmountKrw());
        assertEquals(0, buy.buyableQuantity());
        kis.reply("""
                {"rt_cd":"0","output":{"pdno":"005930","ord_psbl_qty":"0"}}
                """);
        var sell = client.executeRead(member.userId(), id, new KisReadRequest.SellableQuantity("005930"));
        assertEquals(0, sell.sellableQuantity());
        assertEquals(4, kis.requests.size());
        assertTrue(kis.requests.get(1).startsWith("POST /oauth2/tokenP "));
        assertTrue(kis.requests.getLast().contains("Bearer renewed"));
    }

    @Test void rejectsUnsafeInputsAndUnauthorizedCapacityReads() throws Exception {
        long id = link();
        kis.reset();
        assertThrows(IllegalArgumentException.class, () -> new KisReadRequest.BuyableAmount("005930", 0L));
        assertThrows(IllegalArgumentException.class, () -> new KisReadRequest.BuyableAmount("005930", -1L));
        assertThrows(IllegalArgumentException.class, () -> new KisReadRequest.BuyableAmount("005930&PDNO=X"));
        assertThrows(IllegalArgumentException.class, () -> new KisReadRequest.SellableQuantity("930"));
        var other = member(true);
        for (KisReadRequest<?> request : List.of(new KisReadRequest.BuyableAmount("005930"),
                new KisReadRequest.SellableQuantity("005930"))) {
            var error = assertThrows(ResponseStatusException.class,
                    () -> client.executeRead(other.userId(), id, request));
            assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
        }
        assertTrue(kis.requests.isEmpty());
    }

    @Test void incompleteCapacityResponsesAreNotTreatedAsZeroOrFullBalance() throws Exception {
        long id = link();
        kis.reset();
        var buy = new KisReadRequest.BuyableAmount("005930");
        var sell = new KisReadRequest.SellableQuantity("005930");
        for (String output : List.of(
                "{\"max_buy_amt\":\"100\",\"max_buy_qty\":\"1\"}",
                "{\"nrcvb_buy_amt\":\"-1\",\"nrcvb_buy_qty\":\"1\"}",
                "{\"nrcvb_buy_amt\":\"100\",\"nrcvb_buy_qty\":\"1.5\"}")) {
            kis.reply("{\"rt_cd\":\"0\",\"output\":" + output + "}");
            var error = assertThrows(ResponseStatusException.class,
                    () -> client.executeRead(member.userId(), id, buy));
            assertEquals(HttpStatus.BAD_GATEWAY, error.getStatusCode());
        }
        for (String output : List.of("[]", "{\"pdno\":\"005930\",\"cblc_qty\":\"9\"}",
                "{\"pdno\":\"000660\",\"ord_psbl_qty\":\"3\"}",
                "{\"pdno\":\"005930\",\"ord_psbl_qty\":\"-1\"}")) {
            kis.reply("{\"rt_cd\":\"0\",\"output\":" + output + "}");
            var error = assertThrows(ResponseStatusException.class,
                    () -> client.executeRead(member.userId(), id, sell));
            assertEquals(HttpStatus.BAD_GATEWAY, error.getStatusCode());
        }
        kis.reply(200, "{\"rt_cd\":\"0\",\"output\":{\"pdno\":\"005930\",\"ord_psbl_qty\":\"3\"}}", "M");
        var partial = assertThrows(ResponseStatusException.class,
                () -> client.executeRead(member.userId(), id, sell));
        assertEquals(HttpStatus.BAD_GATEWAY, partial.getStatusCode());
    }

    @Test void marketRenewalDoesNotAffectBalanceAndDoesNotRetryTimeouts() throws Exception {
        long id = link();
        kis.reset();
        var request = new CurrentPrice(Market.KRX, "005930");
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(TOKEN.replace("sample-token", "new-token"));
        kis.reply("{\"rt_cd\":\"0\",\"output\":{\"stck_shrn_iscd\":\"005930\",\"stck_prpr\":\"70000\"}}");
        assertEquals(new KisReadRequest.Price(Market.KRX, "005930", new BigDecimal("70000")),
                client.executeRead(member.userId(), id, request));
        kis.reply(EMPTY);
        client.executeRead(member.userId(), id, new KisReadRequest.Balance());
        assertTrue(kis.requests.get(1).startsWith("POST /oauth2/tokenP "));
        assertTrue(kis.requests.get(2).contains("Bearer new-token"));
        assertTrue(kis.requests.get(3).contains("TTTC8434R"));
        assertTrue(kis.requests.get(3).contains("Bearer sample-token"));
        kis.reply(504, "", "");
        var error = assertThrows(ResponseStatusException.class,
                () -> client.executeRead(member.userId(), id, request));
        assertEquals(HttpStatus.GATEWAY_TIMEOUT, error.getStatusCode());
        assertEquals(5, kis.requests.size());
    }

    @Test void malformedPriceAndRepeatedExpiryCannotBecomeSuccessfulQuotes() throws Exception {
        long id = link();
        kis.reset();
        var request = new CurrentPrice(Market.KRX, "005930");
        kis.reply("{\"rt_cd\":\"0\",\"output\":{\"stck_shrn_iscd\":\"005930\"}}");
        var missing = assertThrows(ResponseStatusException.class,
                () -> client.executeRead(member.userId(), id, request));
        assertEquals(HttpStatus.BAD_GATEWAY, missing.getStatusCode());
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(TOKEN);
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        var expired = assertThrows(ResponseStatusException.class,
                () -> client.executeRead(member.userId(), id, request));
        assertEquals(HttpStatus.BAD_GATEWAY, expired.getStatusCode());
        assertEquals(4, kis.requests.size());
    }

    @Test void legacyMockIsNeverListedReadRefreshedOrConverted() throws Exception {
        long legacy = db.queryForObject("""
                INSERT INTO broker_accounts (user_id, broker, is_mock, account_ref)
                VALUES (?, 'KIS', true, ?) RETURNING id
                """, Long.class, member.userId(), UUID.randomUUID());
        var bytes = new byte[32];
        db.update("""
                INSERT INTO broker_account_credentials
                (broker_account_id, account_fingerprint, key_version, nonce, ciphertext)
                VALUES (?, ?, 1, ?, ?)
                """, legacy, bytes, new byte[12], bytes);
        assertTrue(accounts.list(member.userId()).isEmpty());
        accounts.refreshToken(legacy);
        assertPriceDenied(member.userId(), legacy);
        mvc.perform(get(API + "/" + legacy + "/balance").session(session(member)))
                .andExpect(status().isNotFound());
        assertTrue(kis.requests.isEmpty());
        long id = link();
        assertNotEquals(legacy, id);
        var binding = new KisAccountResolver.Binding(member.userId(), id);
        assertFalse(resolver.activeBindings().contains(binding));
        db.update("UPDATE users SET status='ACTIVE' WHERE id=?", member.userId());
        assertEquals(List.of(binding), resolver.activeBindings().stream()
                .filter(b -> b.userId() == member.userId()).toList());
        mvc.perform(get(API).session(session(member))).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].environment").value("REAL"))
                .andExpect(jsonPath("$.data[0].accountId").value(id));
        accounts.disconnect(member.userId(), id);
        assertFalse(resolver.activeBindings().contains(binding));
        assertNull(db.queryForObject("SELECT kis_connected_at FROM users WHERE id = ?",
                java.sql.Timestamp.class, member.userId()));
        assertArrayEquals(bytes, db.queryForObject("""
                SELECT ciphertext FROM broker_account_credentials c JOIN broker_accounts a
                ON c.broker_account_id = a.id WHERE a.id = ? AND a.is_mock
                """, byte[].class, legacy));
    }

    private void assertPriceDenied(long userId, long id) {
        var error = assertThrows(ResponseStatusException.class,
                () -> client.executeRead(userId, id, new CurrentPrice(Market.KRX, "005930")));
        assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    }

    @Test void anotherUserOrDisconnectedAccountCannotTriggerLookup() throws Exception {
        long id = link();
        kis.reset();
        var other = member(true);
        assertPriceDenied(other.userId(), id);
        String path = API + "/" + id + "/balance";
        mvc.perform(get(path).session(session(other)).param("userId", "" + member.userId()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        accounts.disconnect(member.userId(), id);
        assertPriceDenied(member.userId(), id);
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
                .andExpect(jsonPath("$.code").value("KIS_AUTH_FAILED"))
                .andExpect(content().string(not(containsString("fixture-secret"))));
        kis.reply(200, FIRST, "M");
        kis.reply(200, FIRST, "M");
        mvc.perform(connect(INPUT)).andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("BAD_GATEWAY"));
        assertTrue(accounts.list(member.userId()).isEmpty());
    }

    @Test void invalidTokenTriggersOneRetryAndOnlyReplacementIsReused() throws Exception {
        String path = API + "/" + link() + "/balance";
        kis.reset();
        kis.reply(403, "{\"msg_cd\":\"EGW00121\"}", "");
        kis.reply(TOKEN.replace("sample-token", "updated"));
        kis.reply(EMPTY);
        kis.reply(EMPTY);
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk());
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk());
        assertEquals(4, kis.requests.size());
        assertTrue(kis.requests.get(1).startsWith("POST /oauth2/tokenP"));
        assertTrue(kis.requests.get(2).contains("Bearer updated"));
        assertTrue(kis.requests.get(3).contains("Bearer updated"));
    }

    @Test void rejectedConnectionTokensAreNeverReusedAndIssuanceIsNotRetried() throws Exception {
        for (int i = 0; i < 2; i++) {
            kis.reply(TOKEN);
            kis.reply(403, "{\"msg_cd\":\"EGW00121\"}", "");
        }
        mvc.perform(connect(INPUT)).andExpect(status().isBadGateway());
        assertEquals(4, kis.requests.size());
        kis.reply(403, "{\"error_code\":\"EGW00121\"}", "");
        mvc.perform(connect(INPUT)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("KIS_AUTH_FAILED"));
        assertEquals(5, kis.requests.size());
        assertTrue(kis.requests.getLast().startsWith("POST /oauth2/tokenP"));
        assertTrue(accounts.list(member.userId()).isEmpty());
    }

    @Test void invalidTokenFollowedByExpiryStopsAfterOneRetry() throws Exception {
        String path = API + "/" + link() + "/balance";
        kis.reset();
        kis.reply(403, "{\"error_code\":\"EGW00121\"}", "");
        kis.reply(TOKEN);
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway());
        assertEquals(3, kis.requests.size());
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
                .andExpect(jsonPath("$.data.depositKrw").value(123456))
                .andExpect(jsonPath("$.data.d2EstimatedDepositKrw").value(0));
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
