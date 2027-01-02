package com.stock.api.briefing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.jayway.jsonpath.JsonPath;
import com.stock.api.auth.AccountSession;
import com.stock.api.auth.TestSessions;
import com.stock.api.common.exception.AccessDenied;
import com.stock.api.kis.KisBalanceClient;
import com.stock.api.kis.MockKisConfig;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** 보유 종목으로 거르기. 계좌 소유권은 실제 표로 확인하고 한투 잔고만 대역으로 둔다. */
@SpringBootTest(properties = {"GOOGLE_CLIENT_ID=test-client", "GOOGLE_CLIENT_SECRET=test-secret"})
@ActiveProfiles({"local", "google"})
@Import(MockKisConfig.class)
@ContextConfiguration(initializers = BriefingHoldingsApiTest.OwnDatabase.class)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class BriefingHoldingsApiTest {
    private static final String LIST = "/api/briefing/news";
    private static final String DATABASE = "briefing_test_" + UUID.randomUUID().toString().replace("-", "");
    private static String adminUrl;
    private static String user;
    private static String password;

    static class OwnDatabase implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override public void initialize(ConfigurableApplicationContext context) {
            var environment = context.getEnvironment();
            adminUrl = environment.getRequiredProperty("spring.datasource.url");
            user = environment.getRequiredProperty("spring.datasource.username");
            password = environment.getRequiredProperty("spring.datasource.password");
            String testUrl = BriefingNewsApiTest.redirect(adminUrl, DATABASE);
            execute("CREATE DATABASE " + DATABASE);
            TestPropertyValues.of("spring.datasource.url=" + testUrl).applyTo(context);
        }
    }

    @AfterAll static void dropDatabase() {
        if (adminUrl != null) execute("DROP DATABASE IF EXISTS " + DATABASE + " WITH (FORCE)");
    }

    private static void execute(String sql) {
        try (var connection = DriverManager.getConnection(adminUrl, user, password);
                var statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired MockKisConfig.Stub kis;
    @MockitoBean KisBalanceClient balances;
    private long owner;
    private long account;
    private MockHttpSession session;

    @BeforeEach void setup() {
        assertEquals(DATABASE, db.queryForObject("SELECT current_database()", String.class));
        db.execute("DROP SCHEMA IF EXISTS ai CASCADE");
        BriefingNewsApiTest.createDocuments(db);
        kis.reset();
        owner = member();
        account = account(owner, false);
        session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, TestSessions.of(owner, true));
        news("1", "2026-12-24", "005930", "000660");
        news("2", "2026-12-23", "035420");
        news("3", "2026-12-22", "000660");
    }

    @AfterEach void noBrokerCalls() {
        assertTrue(kis.requests.isEmpty());
    }

    @Test void filtersByTheHoldingsOfTheMembersAccount() throws Exception {
        holds(account, "005930", "000660");

        var list = mvc.perform(holdings(account).session(session)).andExpect(status().isOk());
        list.andExpect(jsonPath("$.data.total").value(2)).andExpect(jsonPath("$.data.warnings").isEmpty());
        // 보유한 두 종목에 걸린 문서도 한 번만 나온다.
        assertEquals(List.of("PUBLISHER:1", "PUBLISHER:3"), ids(holdings(account)));
        verify(balances, org.mockito.Mockito.atLeastOnce()).fetch(owner, account);
    }

    @Test void anAccountWithoutHoldingsWarnsInsteadOfShowingEverything() throws Exception {
        holds(account);

        mvc.perform(holdings(account).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty())
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.warnings").value(org.hamcrest.Matchers.contains("EMPTY_HOLDINGS")));
    }

    @Test void aFailedBalanceLookupIsUnavailableRatherThanEmpty() throws Exception {
        for (RuntimeException failure : List.of(new ResponseStatusException(HttpStatus.BAD_GATEWAY),
                new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT),
                new AccessDenied(AccessDenied.Reason.KIS_AUTH_FAILED), new IllegalStateException("vault"))) {
            doThrow(failure).when(balances).fetch(owner, account);

            mvc.perform(holdings(account).session(session)).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                    .andExpect(jsonPath("$.data").doesNotExist());
        }
    }

    @Test void refusesAccountsTheMemberDoesNotOwn() throws Exception {
        long others = account(member(), false);
        long simulated = account(owner, true);
        long disconnected = account(owner, false);
        db.update("UPDATE broker_accounts SET disconnected_at = now() WHERE id = ?", disconnected);

        for (long id : List.of(others, simulated, disconnected, 999_999L, -1L)) {
            mvc.perform(holdings(id).session(session)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        }
        verify(balances, never()).fetch(anyLong(), anyLong());
    }

    @Test void readsTheBalanceAgainForTheNextPage() throws Exception {
        holds(account, "005930", "000660");
        String first = body(holdings(account).param("limit", "1"));
        String cursor = JsonPath.read(first, "$.data.nextCursor");

        // 두 페이지 사이에 팔고 산 결과가 다음 페이지에 반영된다.
        holds(account, "035420");

        assertEquals(List.of("PUBLISHER:2"), ids(holdings(account).param("limit", "1").param("cursor", cursor)));
        verify(balances, times(2)).fetch(owner, account);
    }

    @Test void rejectsACursorFromAnotherAccount() throws Exception {
        long second = account(owner, false);
        holds(account, "005930", "000660");
        holds(second, "005930", "000660");
        String first = body(holdings(account).param("limit", "1"));
        String cursor = JsonPath.read(first, "$.data.nextCursor");

        assertEquals(List.of("PUBLISHER:3"), ids(holdings(account).param("limit", "1").param("cursor", cursor)));
        mvc.perform(holdings(second).param("cursor", cursor).session(session)).andExpect(status().isBadRequest());
    }

    private long member() {
        return db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
    }

    private long account(long userId, boolean simulated) {
        long id = db.queryForObject("""
                INSERT INTO broker_accounts(user_id, broker, is_mock, account_ref)
                VALUES (?, 'KIS', ?, ?) RETURNING id
                """, Long.class, userId, simulated, UUID.randomUUID());
        db.update("""
                INSERT INTO broker_account_credentials(broker_account_id, account_fingerprint, key_version, nonce, ciphertext)
                VALUES (?, ?, 1, ?, ?)
                """, id, ByteBuffer.allocate(32).putLong(id).array(), ByteBuffer.allocate(12).putLong(id).array(),
                new byte[32]);
        return id;
    }

    private void holds(long accountId, String... symbols) {
        var holdings = Arrays.stream(symbols).map(symbol -> new KisBalanceClient.Holding(symbol, "종목 " + symbol, 1,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ONE, null)).toList();
        doReturn(new KisBalanceClient.Balance(Instant.now(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, holdings)).when(balances).fetch(owner, accountId);
    }

    private void news(String id, String date, String... symbols) {
        db.update("""
                INSERT INTO ai.briefing_documents_v1 (source, document_id, document_version, document_type, publisher,
                    title, published_date, body_text, symbols)
                VALUES ('PUBLISHER', ?, 1, 'NEWS', '예시신문', ?, ?::date, '본문', ?)
                """, id, "기사 " + id, date, symbols);
    }

    private static MockHttpServletRequestBuilder holdings(long accountId) {
        return get(LIST).param("scope", "보유").param("accountId", Long.toString(accountId));
    }

    private String body(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private List<String> ids(MockHttpServletRequestBuilder request) throws Exception {
        return JsonPath.read(body(request), "$.data.items[*].id");
    }
}
