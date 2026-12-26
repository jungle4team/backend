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
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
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

@SpringBootTest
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
            "ord_psbl_qty":"0","pchs_avg_pric":"70000.11","prpr":"73500","fltt_rt":"-0.4",
            "evlu_pfls_amt":"34998.90","evlu_pfls_rt":"5.00"},{"hldg_qty":"0"}],
            "output2":[{"dnca_tot_amt":"99000","nxdy_excc_amt":"95000","prvs_rcdl_excc_amt":"91000"}],
            "ctx_area_fk100":"key ","ctx_area_nk100":"next+1"}
            """;
    @Autowired MockMvc mvc;
    @Autowired Stub kis;
    @Autowired SocialUserService users;
    @Autowired BrokerAccountService accounts;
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
        kis.reset();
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

    @Test void sessionConsentCsrfAndInputAreRequiredBeforeKis() throws Exception {
        mvc.perform(get(API).param("userId", "1")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(get(API).session(session(member(false)))).andExpect(status().isForbidden());
        mvc.perform(post(API).session(session(member)).contentType("application/json").content(INPUT))
                .andExpect(status().isForbidden());
        mvc.perform(connect(INPUT.replace("REAL", "MOCK"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(connect(INPUT.replace("00123456", "1"))).andExpect(status().isBadRequest());
        mvc.perform(get(API).session(session(member))).andExpect(jsonPath("$.data").isEmpty());
        assertTrue(kis.requests.isEmpty());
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
        kis.reply(200, FIRST, "F");
        kis.reply(200, EMPTY, "E");
        mvc.perform(get(API + "/" + id + "/balance").session(session(member)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.depositKrw").value(99000))
                .andExpect(jsonPath("$.data.environment").value("REAL"))
                .andExpect(jsonPath("$.data.d2EstimatedDepositKrw").value(91000))
                .andExpect(jsonPath("$.data.holdings.length()").value(1))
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
                {"rt_cd":"0","output1":[],"output2":[{"dnca_tot_amt":"123456","prvs_rcdl_excc_amt":"-1500"}]}
                """);
        mvc.perform(get(path).session(session(member))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.depositKrw").value(123456))
                .andExpect(jsonPath("$.data.d2EstimatedDepositKrw").value(-1500));
        for (String summary : List.of(
                "{\"dnca_tot_amt\":\"123456\",\"nxdy_excc_amt\":\"99999\"}",
                "{\"dnca_tot_amt\":\"123456\",\"prvs_rcdl_excc_amt\":\"invalid\"}")) {
            kis.reply("{\"rt_cd\":\"0\",\"output1\":[],\"output2\":[" + summary + "]}");
            mvc.perform(get(path).session(session(member))).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("BAD_GATEWAY"))
                    .andExpect(jsonPath("$.data").doesNotExist());
        }
        assertEquals(3, kis.requests.size());
    }

    @Test void balanceAndPriceShareAuthAndOnlyUseApprovedReads() throws Exception {
        long id = link();
        kis.reset();
        var codes = Map.of(Market.KRX, "J", Market.NXT, "NX", Market.INTEGRATED, "UN");
        for (var market : Market.values()) {
            kis.reply("{\"rt_cd\":\"0\",\"output\":{\"stck_prpr\":\"73500\"}}");
            var price = client.executeRead(member.userId(), id, new CurrentPrice(market, "005930"));
            assertEquals(new KisReadRequest.Price(market, "005930", new BigDecimal("73500")), price);
            String request = kis.requests.getLast();
            assertTrue(request.startsWith("GET /uapi/domestic-stock/v1/quotations/inquire-price?"
                    + "FID_COND_MRKT_DIV_CODE=" + codes.get(market) + "&FID_INPUT_ISCD=005930 "));
            assertTrue(request.contains("FHKST01010100"));
            assertTrue(request.contains("Bearer sample-token"));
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
            assertTrue(request.contains("Bearer sample-token"));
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
        kis.reply("{\"rt_cd\":\"0\",\"output\":{\"stck_prpr\":\"123\"}}");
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

    @Test void domesticCashBuyingPowerAndSellableSharesUseDedicatedReads() throws Exception {
        long id = link();
        kis.reset();
        String buying = """
                {"rt_cd":"0","output":{"nrcvb_buy_amt":"90000","nrcvb_buy_qty":"1",
                "max_buy_amt":"270000","max_buy_qty":"3","ord_psbl_cash":"100000"}}
                """;
        kis.reply(buying);
        var power = client.executeRead(member.userId(), id, new KisReadRequest.BuyableAmount("005930"));
        assertEquals(new KisReadRequest.BuyingPower("005930", new BigDecimal("90000"), 1), power);
        String path = "GET /uapi/domestic-stock/v1/trading/inquire-psbl-";
        String account = "?CANO=00123456&ACNT_PRDT_CD=01&PDNO=005930";
        assertTrue(kis.requests.getFirst().startsWith(path + "order" + account
                + "&ORD_UNPR=0&ORD_DVSN=01&CMA_EVLU_AMT_ICLD_YN=N&OVRS_ICLD_YN=N TTTC8908R "));
        kis.reply(buying);
        client.executeRead(member.userId(), id, new KisReadRequest.BuyableAmount("005930", 72000L));
        assertTrue(kis.requests.getLast().contains("&ORD_UNPR=72000&ORD_DVSN=00&"));
        kis.reply("""
                {"rt_cd":"0","output":[{"pdno":"005930","cblc_qty":"10","ord_psbl_qty":"3"}]}
                """);
        var sell = client.executeRead(member.userId(), id, new KisReadRequest.SellableQuantity("005930"));
        assertEquals(new KisReadRequest.SellingPower("005930", 3), sell);
        assertTrue(kis.requests.getLast().startsWith(path + "sell" + account + " TTTC8408R "));
        assertEquals(3, kis.requests.size());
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

    @Test void priceRenewalIsReusedByBalanceAndDoesNotRetryTimeouts() throws Exception {
        long id = link();
        kis.reset();
        var request = new CurrentPrice(Market.KRX, "005930");
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(TOKEN.replace("sample-token", "new-token"));
        kis.reply("{\"rt_cd\":\"0\",\"output\":{\"stck_prpr\":\"70000\"}}");
        client.executeRead(member.userId(), id, request);
        kis.reply(EMPTY);
        client.executeRead(member.userId(), id, new KisReadRequest.Balance());
        assertTrue(kis.requests.get(1).startsWith("POST /oauth2/tokenP "));
        assertTrue(kis.requests.get(2).contains("Bearer new-token"));
        assertTrue(kis.requests.get(3).contains("TTTC8434R"));
        assertTrue(kis.requests.get(3).contains("Bearer new-token"));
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
        kis.reply("{\"rt_cd\":\"0\",\"output\":{}}");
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
        mvc.perform(get(API).session(session(member))).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].environment").value("REAL"))
                .andExpect(jsonPath("$.data[0].accountId").value(id));
        accounts.disconnect(member.userId(), id);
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
