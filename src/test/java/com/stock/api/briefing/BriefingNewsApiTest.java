package com.stock.api.briefing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.jayway.jsonpath.JsonPath;
import com.stock.api.auth.AccountSession;
import com.stock.api.auth.TestSessions;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

/**
 * ai.briefing_documents_v1은 AI 서버 소유라 Flyway에 없다. 같은 stock DB에 실제 View가 생겨도 건드리지 않도록
 * 이 테스트만 쓰는 데이터베이스를 만들고, 그 안에 같은 모양의 표를 둔다.
 */
@SpringBootTest(properties = {"GOOGLE_CLIENT_ID=test-client", "GOOGLE_CLIENT_SECRET=test-secret"})
@ActiveProfiles("google")
@ContextConfiguration(initializers = BriefingNewsApiTest.OwnDatabase.class)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class BriefingNewsApiTest {
    private static final String LIST = "/api/briefing/news";
    private static final String ITEM = LIST + "/{id}";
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
            admin("CREATE DATABASE " + DATABASE);
            String url = adminUrl.replaceFirst("(//[^/]+/)[^?]+", "$1" + DATABASE);
            TestPropertyValues.of("spring.datasource.url=" + url).applyTo(context);
        }
    }

    @AfterAll static void dropDatabase() {
        if (adminUrl != null) admin("DROP DATABASE IF EXISTS " + DATABASE + " WITH (FORCE)");
    }

    private static void admin(String sql) {
        try (var connection = DriverManager.getConnection(adminUrl, user, password);
                var statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    private MockHttpSession session;

    @BeforeEach void setup() {
        db.execute("CREATE SCHEMA ai");
        db.execute("""
                CREATE TABLE ai.briefing_documents_v1 (
                    normalized_id uuid NOT NULL DEFAULT gen_random_uuid(),
                    source text NOT NULL, document_id text NOT NULL, document_version integer NOT NULL,
                    document_type text NOT NULL, publisher text NOT NULL, title text NOT NULL, original_url text,
                    published_date date NOT NULL, published_at timestamptz, body_text text NOT NULL,
                    original_filing_id text, symbols text[] NOT NULL,
                    UNIQUE (source, document_id))
                """);
        session = login(true);
    }

    @Test void listAndDetailMatchTheStoredArticleAndDisclosure() throws Exception {
        long sector = db.queryForObject("INSERT INTO sectors(code, name) VALUES ('TEST', '반도체') RETURNING id", Long.class);
        db.update("""
                INSERT INTO stocks(market, symbol, isin, name, stock_type, sector_id, sector_source_symbol,
                                   sector_basis, sector_as_of)
                VALUES ('KOSPI', '005930', 'KR7005930003', '삼성전자', 'COMMON', ?, '005930', 'TEST', '2026-12-24')
                """, sector);
        listing("KOSPI", "000660", "SK하이닉스", true);
        listing("KOSPI", "035420", "NAVER", false);
        insert("PUBLISHER", "102", 3, "NEWS", "예시신문", "삼성전자 생산라인 증설 검토", "https://example.org/102?a=1&b=2",
                "2026-12-24", "2026-12-24T05:20:59Z", "본문은 응답에 싣지 않는다", null, "005930", "000660", "035420", "999999");
        insert("DART", "20261224000002", 1, "DISCLOSURE", "DART", "[정정] 단일판매ㆍ공급계약체결",
                "https://dart.example.org/rcp?no=20261224000002", "2026-12-24", null, "공시 본문", "20261224000001",
                "005930");

        var list = ok(get(LIST));
        list.andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.asOf").value(org.hamcrest.Matchers.endsWith("+09:00")))
                .andExpect(jsonPath("$.data.warnings").isEmpty())
                .andExpect(jsonPath("$.data.sectors").isEmpty())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.nextCursor").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.items[0].text").doesNotExist())
                // 종목 목록에 없거나 상장폐지된 코드는 문서에는 남고 stocks에서만 빠진다.
                .andExpect(jsonPath("$.data.stocks[*].symbol").value(org.hamcrest.Matchers.contains("005930", "000660")));
        String news = "$.data.items[0]";
        list.andExpect(jsonPath(news + ".id").value("PUBLISHER:102"))
                .andExpect(jsonPath(news + ".version").value(3))
                .andExpect(jsonPath(news + ".kind").value("기사"))
                .andExpect(jsonPath(news + ".date").value("2026-12-24"))
                .andExpect(jsonPath(news + ".time").value("14:20"))
                .andExpect(jsonPath(news + ".source").value("예시신문"))
                .andExpect(jsonPath(news + ".title").value("삼성전자 생산라인 증설 검토"))
                .andExpect(jsonPath(news + ".symbols").value(org.hamcrest.Matchers.contains(
                        "005930", "000660", "035420", "999999")))
                .andExpect(jsonPath(news + ".url").value("https://example.org/102?a=1&b=2"));
        String filing = "$.data.items[1]";
        list.andExpect(jsonPath(filing + ".id").value("DART:20261224000002"))
                .andExpect(jsonPath(filing + ".kind").value("공시"))
                .andExpect(jsonPath(filing + ".date").value("2026-12-24"))
                .andExpect(jsonPath(filing + ".source").value("DART"))
                .andExpect(jsonPath(filing + ".title").value("[정정] 단일판매ㆍ공급계약체결"))
                .andExpect(jsonPath(filing + ".url").value("https://dart.example.org/rcp?no=20261224000002"))
                .andExpect(jsonPath(filing + ".originalId").value("DART:20261224000001"));
        String body = list.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertNull(JsonPath.read(body, filing + ".time"));
        assertNull(JsonPath.read(body, filing + ".updatedAt"));
        assertNull(JsonPath.read(body, news + ".originalId"));
        assertEquals("반도체", JsonPath.read(body, "$.data.stocks[0].sector"));
        assertEquals("삼성전자", JsonPath.read(body, "$.data.stocks[0].name"));
        assertNull(JsonPath.read(body, "$.data.stocks[0].changePct"));
        assertNull(JsonPath.read(body, "$.data.stocks[0].quoteAt"));
        assertNull(JsonPath.read(body, "$.data.stocks[1].sector"));

        for (int i = 0; i < 2; i++) {
            String item = "$.data.items[" + i + "]";
            java.util.Map<String, Object> listed = JsonPath.read(body, item);
            String detail = ok(get(ITEM, listed.get("id")).param("version", listed.get("version").toString()))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            java.util.Map<String, Object> shown = JsonPath.read(detail, "$.data.item");
            var expected = new java.util.LinkedHashMap<>(listed);
            expected.put("text", null);
            expected.put("access", "LINK_ONLY");
            assertEquals(expected, shown);
        }
    }

    @Test void sameTimeDocumentsAreSplitIntoFifteenAndOneWithoutRepeats() throws Exception {
        for (int i = 101; i <= 116; i++) news(Integer.toString(i), "2026-12-24", "2026-12-24T01:00:00.123456Z");
        for (String sort : List.of("desc", "asc")) {
            String first = body(get(LIST).param("sort", sort));
            List<String> firstIds = JsonPath.read(first, "$.data.items[*].id");
            String cursor = JsonPath.read(first, "$.data.nextCursor");
            String second = body(get(LIST).param("sort", sort).param("cursor", cursor));
            List<String> secondIds = JsonPath.read(second, "$.data.items[*].id");
            assertEquals(15, firstIds.size());
            assertEquals(1, secondIds.size());
            assertNull(JsonPath.read(second, "$.data.nextCursor"));
            assertEquals(16, (int) JsonPath.read(first, "$.data.total"));
            assertEquals(16, (int) JsonPath.read(second, "$.data.total"));
            var ids = new ArrayList<>(firstIds);
            ids.addAll(secondIds);
            assertEquals(ids.stream().sorted(sort.equals("asc")
                    ? java.util.Comparator.<String>naturalOrder() : java.util.Comparator.<String>reverseOrder())
                    .distinct().toList(), ids);
        }
    }

    @Test void documentsWithoutTimeComeLastWithinTheirDateInBothDirectionsAndAcrossPages() throws Exception {
        filing("20261223000001", "2026-12-23");
        news("1", "2026-12-23", "2026-12-23T00:00:00Z");
        filing("20261224000001", "2026-12-24");
        filing("20261224000002", "2026-12-24");
        news("2", "2026-12-24", "2026-12-23T15:00:00Z");
        news("3", "2026-12-24", "2026-12-24T14:59:00Z");

        var descending = List.of("PUBLISHER:3", "PUBLISHER:2", "DART:20261224000002", "DART:20261224000001",
                "PUBLISHER:1", "DART:20261223000001");
        var ascending = List.of("PUBLISHER:1", "DART:20261223000001",
                "PUBLISHER:2", "PUBLISHER:3", "DART:20261224000001", "DART:20261224000002");
        assertEquals(descending, ids(get(LIST)));
        assertEquals(ascending, ids(get(LIST).param("sort", "asc")));
        assertEquals(descending, pageThrough("desc"));
        assertEquals(ascending, pageThrough("asc"));
        // 한국 시간으로 자정 직후인 문서
        ok(get(LIST).param("sort", "asc").param("from", "2026-12-24"))
                .andExpect(jsonPath("$.data.items[0].time").value("00:00"))
                .andExpect(jsonPath("$.data.items[1].time").value("23:59"));
    }

    @Test void filtersByWordsKindAndDatesBeforePaging() throws Exception {
        insert("NAVER", "1", 1, "NEWS", "새벽경제", "HBM 공급 계약", null, "2026-12-22", "2026-12-22T00:00:00Z",
                "증설 일정은 100% 확정", null);
        insert("PUBLISHER", "2", 1, "NEWS", "예시신문", "반도체 수출", "javascript:alert(1)", "2026-12-23",
                "2026-12-23T00:00:00Z", "hbm 수요", null);
        filing("20261224000001", "2026-12-24");

        assertEquals(List.of("PUBLISHER:2", "NAVER:1"), ids(get(LIST).param("q", "Hbm")));
        assertEquals(List.of("NAVER:1"), ids(get(LIST).param("q", "  공급계약\u3000새벽  100%  ")));
        assertEquals(List.of(), ids(get(LIST).param("q", "hbm 없는말")));
        assertEquals(List.of(), ids(get(LIST).param("q", "_")));
        assertEquals(3, ids(get(LIST).param("q", "  ")).size());
        assertEquals(List.of("DART:20261224000001"), ids(get(LIST).param("kind", "공시")));
        assertEquals(List.of("PUBLISHER:2", "NAVER:1"), ids(get(LIST).param("kind", "기사")));
        assertEquals(List.of("PUBLISHER:2", "NAVER:1"), ids(get(LIST).param("from", "2026-12-22").param("to", "2026-12-23")));
        assertEquals(List.of("PUBLISHER:2"), ids(get(LIST).param("from", "2026-12-23").param("to", "2026-12-23")));
        // 웹 주소가 아니면 링크를 만들지 않는다.
        String body = body(get(LIST).param("q", "수출"));
        assertNull(JsonPath.read(body, "$.data.items[0].url"));

        String first = body(get(LIST).param("q", "hbm").param("limit", "1"));
        assertEquals(2, (int) JsonPath.read(first, "$.data.total"));
        String cursor = JsonPath.read(first, "$.data.nextCursor");
        assertEquals(List.of("NAVER:1"), ids(get(LIST).param("q", " HBM ").param("limit", "50").param("cursor", cursor)));
        for (var changed : List.of(get(LIST).param("cursor", cursor),
                get(LIST).param("q", "hbm").param("sort", "asc").param("cursor", cursor),
                get(LIST).param("q", "hbm").param("kind", "기사").param("cursor", cursor),
                get(LIST).param("q", "hbm").param("from", "2026-12-01").param("cursor", cursor),
                get(LIST).param("q", "hbm").param("to", "2026-12-31").param("cursor", cursor))) {
            mvc.perform(changed.session(session)).andExpect(status().isBadRequest());
        }
    }

    @Test void rejectsInvalidRequestsAndHidesOldVersions() throws Exception {
        insert("PUBLISHER", "102", 2, "NEWS", "예시신문", "수정본", null, "2026-12-24", null, "본문", null);
        for (var request : List.of(get(LIST).param("limit", "0"), get(LIST).param("limit", "51"),
                get(LIST).param("limit", "열"), get(LIST).param("kind", "NEWS"), get(LIST).param("sort", "newest"),
                get(LIST).param("from", "2026-12-25").param("to", "2026-12-24"), get(LIST).param("from", "2026-13-01"),
                get(LIST).param("to", "+999999999-01-01"), get(LIST).param("q", "가".repeat(101)),
                get(LIST).param("q", "a\u0000"), get(LIST).param("cursor", "!!"), get(LIST).param("cursor", "aGVsbG8"),
                get(ITEM, "PUBLISHER:102"), get(ITEM, "PUBLISHER:102").param("version", "0"),
                get(ITEM, "PUBLISHER:102").param("version", "둘"))) {
            mvc.perform(request.session(session)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
        for (var request : List.of(get(ITEM, "PUBLISHER:102").param("version", "1"),
                get(ITEM, "PUBLISHER:102").param("version", "3"), get(ITEM, "NAVER:102").param("version", "2"),
                get(ITEM, "PUBLISHER").param("version", "2"), get(ITEM, "102").param("version", "2"))) {
            mvc.perform(request.session(session)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        }
        ok(get(ITEM, "PUBLISHER:102").param("version", "2")).andExpect(jsonPath("$.data.item.title").value("수정본"));
        ok(get(LIST).param("limit", "50").param("q", "가".repeat(100))).andExpect(jsonPath("$.data.total").value(0));
    }

    @Test void requiresTheExistingLoginAndConsent() throws Exception {
        for (var request : List.of(get(LIST), get(ITEM, "PUBLISHER:102").param("version", "1"))) {
            mvc.perform(request).andExpect(status().isUnauthorized());
        }
        mvc.perform(get(LIST).session(login(false))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
    }

    @Test void reportsAnUnavailableViewInsteadOfAnEmptyList() throws Exception {
        db.execute("DROP TABLE ai.briefing_documents_v1");
        mvc.perform(get(LIST).session(session)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    private MockHttpSession login(boolean consented) {
        String status = consented ? "ACTIVE" : "PENDING";
        long id = db.queryForObject("INSERT INTO users(status) VALUES (?) RETURNING id", Long.class, status);
        var login = new MockHttpSession();
        login.setAttribute(AccountSession.ATTRIBUTE, TestSessions.of(id, consented));
        return login;
    }

    private void listing(String market, String symbol, String name, boolean active) {
        db.update("INSERT INTO stocks(market, symbol, isin, name, stock_type, is_active) VALUES (?, ?, 'KR0000000000', ?, 'COMMON', ?)",
                market, symbol, name, active);
    }

    private void news(String id, String date, String at) {
        insert("PUBLISHER", id, 1, "NEWS", "예시신문", "기사 " + id, null, date, at, "본문", null);
    }

    private void filing(String id, String date) {
        insert("DART", id, 1, "DISCLOSURE", "DART", "공시 " + id, null, date, null, "본문", null);
    }

    private void insert(String source, String id, int version, String type, String publisher, String title, String url,
            String date, String at, String text, String originalFiling, String... symbols) {
        db.update("""
                INSERT INTO ai.briefing_documents_v1 (source, document_id, document_version, document_type, publisher,
                    title, original_url, published_date, published_at, body_text, original_filing_id, symbols)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::date, ?::timestamptz, ?, ?, ?)
                """, source, id, version, type, publisher, title, url, date, at, text, originalFiling, symbols);
    }

    private org.springframework.test.web.servlet.ResultActions ok(MockHttpServletRequestBuilder request)
            throws Exception {
        return mvc.perform(request.session(session)).andExpect(status().isOk());
    }

    private String body(MockHttpServletRequestBuilder request) throws Exception {
        return ok(request).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private List<String> ids(MockHttpServletRequestBuilder request) throws Exception {
        return JsonPath.read(body(request), "$.data.items[*].id");
    }

    private List<String> pageThrough(String sort) throws Exception {
        var ids = new ArrayList<String>();
        String cursor = null;
        do {
            var request = get(LIST).param("sort", sort).param("limit", "1");
            if (cursor != null) request.param("cursor", cursor);
            String body = body(request);
            ids.addAll(JsonPath.read(body, "$.data.items[*].id"));
            cursor = JsonPath.read(body, "$.data.nextCursor");
        } while (cursor != null);
        return ids;
    }
}
