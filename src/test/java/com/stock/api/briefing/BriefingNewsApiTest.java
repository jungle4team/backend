package com.stock.api.briefing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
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
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * ai.briefing_documents_v1은 AI 서버 소유라 Flyway에 없다. 같은 stock DB에 실제 View가 생겨도 건드리지 않도록
 * 이 테스트만 쓰는 데이터베이스를 만들고, 그 안에 같은 모양의 표를 둔다.
 */
@SpringBootTest(properties = {"GOOGLE_CLIENT_ID=test-client", "GOOGLE_CLIENT_SECRET=test-secret",
        "springdoc.api-docs.enabled=true"})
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
    private static String testUrl;
    private static String user;
    private static String password;

    static class OwnDatabase implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override public void initialize(ConfigurableApplicationContext context) {
            var environment = context.getEnvironment();
            adminUrl = environment.getRequiredProperty("spring.datasource.url");
            user = environment.getRequiredProperty("spring.datasource.username");
            password = environment.getRequiredProperty("spring.datasource.password");
            testUrl = redirect(adminUrl, DATABASE);
            execute(adminUrl, "CREATE DATABASE " + DATABASE);
            TestPropertyValues.of("spring.datasource.url=" + testUrl).applyTo(context);
        }
    }

    @AfterAll static void dropDatabase() {
        if (adminUrl != null) execute(adminUrl, "DROP DATABASE IF EXISTS " + DATABASE + " WITH (FORCE)");
    }

    /** DB 이름을 바꾼 주소를 드라이버가 임시 DB로 읽지 않으면, 테스트가 기존 DB를 지우게 되므로 멈춘다. */
    static String redirect(String url, String database) {
        String redirected = url.replaceFirst("(//[^/]+/)[^?]+", "$1" + database);
        if (!database.equals(selectedDatabase(redirected))) {
            throw new IllegalStateException("테스트의 DB_URL은 jdbc:postgresql://호스트/DB이름 형식이어야 합니다");
        }
        return redirected;
    }

    /** 드라이버가 이 주소에서 고르는 DB 이름. 연결하지는 않는다. */
    private static String selectedDatabase(String url) {
        try {
            for (var property : DriverManager.getDriver(url).getPropertyInfo(url, new Properties())) {
                if (property.name.equals("PGDBNAME")) return property.value;
            }
            return null;
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void execute(String url, String sql) {
        try (var connection = DriverManager.getConnection(url, user, password);
                var statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean NamedParameterJdbcTemplate jdbc;
    private MockHttpSession session;

    @BeforeEach void setup() {
        // 지우기 전에, 지금 붙은 곳이 이 테스트가 만든 DB인지 확인한다.
        assertEquals(DATABASE, db.queryForObject("SELECT current_database()", String.class));
        // 트랜잭션을 쓰지 않는 테스트가 남긴 표를 지운다.
        db.execute("DROP SCHEMA IF EXISTS ai CASCADE");
        createDocuments(db);
        session = login(true);
    }

    /** ai.briefing_documents_v1과 같은 모양의 대역 표. */
    static void createDocuments(JdbcTemplate db) {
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
                .andExpect(jsonPath("$.data.sectors").value(org.hamcrest.Matchers.contains("반도체")))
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

    @Test void filtersByKindAndDatesBeforePaging() throws Exception {
        insert("NAVER", "1", 1, "NEWS", "새벽경제", "HBM 공급 계약", null, "2026-12-22", "2026-12-22T00:00:00Z",
                "증설 일정은 100% 확정", null);
        insert("PUBLISHER", "2", 1, "NEWS", "예시신문", "반도체 수출", "javascript:alert(1)", "2026-12-23",
                "2026-12-23T00:00:00Z", "hbm 수요", null);
        filing("20261224000001", "2026-12-24");

        // 단어 검색은 제공하지 않으므로 q를 보내도 목록을 거르지 않는다.
        assertEquals(List.of("DART:20261224000001", "PUBLISHER:2", "NAVER:1"), ids(get(LIST).param("q", "없는말")));
        assertEquals(List.of("DART:20261224000001"), ids(get(LIST).param("kind", "공시")));
        assertEquals(List.of("PUBLISHER:2", "NAVER:1"), ids(get(LIST).param("kind", "기사")));
        assertEquals(List.of("PUBLISHER:2", "NAVER:1"), ids(get(LIST).param("from", "2026-12-22").param("to", "2026-12-23")));
        assertEquals(List.of("PUBLISHER:2"), ids(get(LIST).param("from", "2026-12-23").param("to", "2026-12-23")));
        // 웹 주소가 아니면 링크를 만들지 않는다.
        String body = body(get(LIST).param("kind", "기사"));
        assertNull(JsonPath.read(body, "$.data.items[0].url"));

        String first = body(get(LIST).param("kind", "기사").param("limit", "1"));
        assertEquals(2, (int) JsonPath.read(first, "$.data.total"));
        String cursor = JsonPath.read(first, "$.data.nextCursor");
        assertEquals(List.of("NAVER:1"), ids(get(LIST).param("kind", "기사").param("limit", "50").param("cursor", cursor)));
        for (var changed : List.of(get(LIST).param("cursor", cursor),
                get(LIST).param("kind", "기사").param("sort", "asc").param("cursor", cursor),
                get(LIST).param("kind", "공시").param("cursor", cursor),
                get(LIST).param("kind", "기사").param("from", "2026-12-01").param("cursor", cursor),
                get(LIST).param("kind", "기사").param("to", "2026-12-31").param("cursor", cursor))) {
            mvc.perform(changed.session(session)).andExpect(status().isBadRequest());
        }
    }

    @Test void rejectsInvalidRequestsAndHidesOldVersions() throws Exception {
        insert("PUBLISHER", "102", 2, "NEWS", "예시신문", "수정본", null, "2026-12-24", null, "본문", null);
        for (var request : List.of(get(LIST).param("limit", "0"), get(LIST).param("limit", "51"),
                get(LIST).param("limit", "열"), get(LIST).param("kind", "NEWS"), get(LIST).param("sort", "newest"),
                get(LIST).param("from", "2026-12-25").param("to", "2026-12-24"), get(LIST).param("from", "2026-13-01"),
                get(LIST).param("to", "+999999999-01-01"), get(LIST).param("cursor", "!!"),
                get(LIST).param("cursor", "aGVsbG8"),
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
        ok(get(LIST).param("limit", "50")).andExpect(jsonPath("$.data.total").value(1));
    }

    @Test void filtersBySectorAndListsTheSectorsThatHaveNews() throws Exception {
        sectorNews();

        // 같은 업종의 두 종목에 걸린 문서도 한 번만 나온다.
        assertEquals(List.of("PUBLISHER:1", "PUBLISHER:3"), ids(get(LIST).param("sector", "반도체")));
        assertEquals(List.of("PUBLISHER:2", "PUBLISHER:3"), ids(get(LIST).param("sector", "플랫폼")));
        assertEquals(5, ids(get(LIST).param("sector", "")).size());
        for (String none : List.of("조선", "없는업종")) {
            ok(get(LIST).param("sector", none)).andExpect(jsonPath("$.data.items").isEmpty())
                    .andExpect(jsonPath("$.data.total").value(0))
                    .andExpect(jsonPath("$.data.warnings").isEmpty());
        }
        // 업종 목록은 소식이 있는 업종이며 고른 조건에 따라 줄지 않는다. 두 시장에 걸친 코드의 업종은 세지 않는다.
        for (var request : List.of(get(LIST), get(LIST).param("sector", "플랫폼"), get(LIST).param("kind", "공시"))) {
            ok(request).andExpect(jsonPath("$.data.sectors").value(org.hamcrest.Matchers.contains("반도체", "플랫폼")));
        }

        String first = body(get(LIST).param("sector", "반도체").param("limit", "1"));
        assertEquals(2, (int) JsonPath.read(first, "$.data.total"));
        String cursor = JsonPath.read(first, "$.data.nextCursor");
        assertEquals(List.of("PUBLISHER:3"),
                ids(get(LIST).param("sector", "반도체").param("limit", "1").param("cursor", cursor)));
    }

    @Test void filtersByTheMembersOwnWatchlist() throws Exception {
        var stocks = sectorNews();
        watch(session, stocks.get("005930"));
        watch(session, stocks.get("000660"));
        watch(login(true), stocks.get("035420"));

        var mine = ok(get(LIST).param("scope", "관심"));
        mine.andExpect(jsonPath("$.data.total").value(2)).andExpect(jsonPath("$.data.warnings").isEmpty());
        assertEquals(List.of("PUBLISHER:1", "PUBLISHER:3"), ids(get(LIST).param("scope", "관심")));
        // 관심과 업종은 각각 하나 이상의 종목이 맞으면 된다.
        assertEquals(List.of("PUBLISHER:3"), ids(get(LIST).param("scope", "관심").param("sector", "플랫폼")));
        ok(get(LIST).param("scope", "관심").param("kind", "공시"))
                .andExpect(jsonPath("$.data.total").value(0)).andExpect(jsonPath("$.data.warnings").isEmpty());

        // 상장폐지된 관심종목도 코드로 계속 찾는다.
        var other = login(true);
        watch(other, stocks.get("111111"));
        insert("PUBLISHER", "6", 1, "NEWS", "예시신문", "상장폐지", null, "2026-12-19", null, "본문", null, "111111");
        session = other;
        assertEquals(List.of("PUBLISHER:6"), ids(get(LIST).param("scope", "관심")));
    }

    @Test void anEmptyWatchlistWarnsInsteadOfShowingEverything() throws Exception {
        sectorNews();

        ok(get(LIST).param("scope", "관심")).andExpect(jsonPath("$.data.items").isEmpty())
                .andExpect(jsonPath("$.data.stocks").isEmpty())
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.nextCursor").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.warnings").value(org.hamcrest.Matchers.contains("EMPTY_WATCHLIST")))
                .andExpect(jsonPath("$.data.sectors").value(org.hamcrest.Matchers.contains("반도체", "플랫폼")));
    }

    @Test void aFailedWatchlistLookupIsNotReportedAsEmpty() throws Exception {
        sectorNews();
        db.execute("DROP TABLE watchlists");

        mvc.perform(get(LIST).param("scope", "관심").session(session)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @ParameterizedTest
    @CsvSource({"sector,반도체", "scope,관심", "kind,전체"})
    void aFailedStockLookupIsUnavailable(String name, String value) throws Exception {
        sectorNews();
        db.execute("DROP TABLE etf_profiles CASCADE");

        mvc.perform(get(LIST).param(name, value).session(session)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    // 요청마다 따로 열리는 트랜잭션을 확인해야 해서 테스트 트랜잭션 밖에서 돈다. 만든 종목과 업종은 직접 지운다.
    @Test @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void plansSectorQueriesWithTheActualCodesAndOnlyWithinThatRequest() throws Exception {
        long chips = sector("TEST_PLAN", "계획업종");
        long stock = stock("KOSPI", "005930", chips, true);
        try {
            tagged("1", "2026-12-24", "005930");
            // 계획 설정을 제목으로 되돌려 주는 View로 바꿔, 목록을 읽는 트랜잭션의 설정을 확인한다.
            db.execute("ALTER TABLE ai.briefing_documents_v1 RENAME TO documents");
            db.execute("""
                    CREATE VIEW ai.briefing_documents_v1 AS
                    SELECT normalized_id, source, document_id, document_version, document_type, publisher,
                           current_setting('plan_cache_mode') AS title, original_url, published_date, published_at,
                           body_text, original_filing_id, symbols FROM ai.documents""");

            mvc.perform(get(LIST).param("sector", "계획업종").session(session))
                    .andExpect(jsonPath("$.data.items[0].title").value("force_custom_plan"));
            mvc.perform(get(LIST).session(session)).andExpect(jsonPath("$.data.items[0].title").value("auto"));
        } finally {
            db.update("DELETE FROM stocks WHERE id = ?", stock);
            db.update("DELETE FROM sectors WHERE id = ?", chips);
        }
    }

    @Test void holdingsAreUnavailableWhereAccountsAreNotServed() throws Exception {
        sectorNews();

        // google 프로필만으로는 계좌 조회가 없다.
        mvc.perform(get(LIST).param("scope", "보유").param("accountId", "1").session(session))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @Test void rejectsCursorsFromOtherScopesSectorsAndAccounts() throws Exception {
        var stocks = sectorNews();
        watch(session, stocks.get("005930"));
        String first = body(get(LIST).param("scope", "관심").param("sector", "반도체").param("limit", "1"));
        String cursor = JsonPath.read(first, "$.data.nextCursor");

        assertEquals(List.of("PUBLISHER:3"), ids(get(LIST).param("scope", "관심").param("sector", "반도체")
                .param("limit", "1").param("cursor", cursor)));
        for (var changed : List.of(get(LIST).param("scope", "관심").param("cursor", cursor),
                get(LIST).param("sector", "반도체").param("cursor", cursor),
                get(LIST).param("scope", "관심").param("sector", "플랫폼").param("cursor", cursor),
                get(LIST).param("scope", "관심").param("sector", "반도체").param("accountId", "1")
                        .param("cursor", cursor))) {
            mvc.perform(changed.session(session)).andExpect(status().isBadRequest());
        }
    }

    @Test void rejectsInvalidScopeSectorAndAccountValues() throws Exception {
        for (var request : List.of(get(LIST).param("scope", "내것"), get(LIST).param("scope", "보유"),
                get(LIST).param("scope", "보유").param("accountId", ""),
                get(LIST).param("scope", "보유").param("accountId", "abc"),
                get(LIST).param("sector", "반도체\n1"), get(LIST).param("sector", "\u0000"))) {
            mvc.perform(request.session(session)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
    }

    @Test @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void listAndTotalAreReadFromTheSameSnapshot() throws Exception {
        news("101", "2026-12-24", "2026-12-24T01:00:00Z");
        news("102", "2026-12-24", "2026-12-24T02:00:00Z");
        doAnswer(invocation -> {
            Object rows = invocation.callRealMethod();
            // 목록을 읽은 직후 다른 연결에서 문서를 고쳐 커밋한다.
            execute(testUrl, "UPDATE ai.briefing_documents_v1 SET published_date = '2026-12-23' WHERE document_id = '102'");
            return rows;
        }).when(jdbc).query(anyString(), any(SqlParameterSource.class), ArgumentMatchers.<RowMapper<Object>>any());

        String body = body(get(LIST).param("from", "2026-12-24"));
        assertEquals(List.of("PUBLISHER:102", "PUBLISHER:101"), JsonPath.<List<String>>read(body, "$.data.items[*].id"));
        assertEquals(2, (int) JsonPath.read(body, "$.data.total"));
    }

    @Test void dropsNullEntriesInsideTheSymbolArray() throws Exception {
        insert("PUBLISHER", "102", 1, "NEWS", "예시신문", "일부 NULL", null, "2026-12-24", null, "본문", null,
                "005930", null);
        insert("PUBLISHER", "103", 1, "NEWS", "예시신문", "NULL만", null, "2026-12-23", null, "본문", null,
                new String[] {null});

        String body = body(get(LIST));
        assertEquals(List.of("005930"), JsonPath.<List<String>>read(body, "$.data.items[0].symbols"));
        assertEquals(List.of(), JsonPath.<List<String>>read(body, "$.data.items[1].symbols"));
        String detail = body(get(ITEM, "PUBLISHER:102").param("version", "1"));
        assertEquals(List.of("005930"), JsonPath.<List<String>>read(detail, "$.data.item.symbols"));
    }

    @Test void refusesDatabaseUrlsItCannotRedirect() {
        assertEquals("jdbc:postgresql://localhost:5432/t?ssl=false",
                redirect("jdbc:postgresql://localhost:5432/stock?ssl=false", "t"));
        // 마지막 두 주소는 글자는 바뀌지만 드라이버는 기존 stock을 고른다.
        for (String url : List.of("jdbc:postgresql:stock", "jdbc:postgresql:///stock", "jdbc:postgresql://localhost/",
                "jdbc:postgresql://localhost:5432/stock?PGDBNAME=stock",
                "jdbc:postgresql:stock?ApplicationName=http://localhost/backend")) {
            assertThrows(IllegalStateException.class, () -> redirect(url, "t"), url);
        }
    }

    @Test void openApiMarksTheFieldsThatCanBeNull() throws Exception {
        String docs = body(get("/v3/api-docs"));
        for (String field : List.of("BriefingNews.time", "BriefingNews.url", "BriefingNews.updatedAt",
                "BriefingNews.originalId", "BriefingNewsDetail.time", "BriefingNewsDetail.text",
                "BriefingStock.sector", "BriefingStock.changePct", "BriefingStock.quoteAt", "BriefingFeed.nextCursor")) {
            String[] name = field.split("\\.");
            Object type = JsonPath.read(docs, "$.components.schemas.%s.properties.%s.type".formatted(name[0], name[1]));
            assertTrue(type instanceof List<?> types && types.contains("null"), field + " " + type);
        }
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

    /** 업종이 다른 종목과 그 소식. 돌려주는 값은 종목코드별 id다. */
    private java.util.Map<String, Long> sectorNews() {
        long chips = sector("TEST_CHIPS", "반도체");
        long platform = sector("TEST_PLATFORM", "플랫폼");
        long ships = sector("TEST_SHIPS", "조선");
        var stocks = new java.util.HashMap<String, Long>();
        stocks.put("005930", stock("KOSPI", "005930", chips, true));
        stocks.put("000660", stock("KOSPI", "000660", chips, true));
        stocks.put("035420", stock("KOSPI", "035420", platform, true));
        stocks.put("009540", stock("KOSPI", "009540", ships, true));
        stocks.put("111111", stock("KOSPI", "111111", ships, false));
        // 두 시장에 같은 코드가 있어 어느 종목인지 알 수 없다.
        stock("KOSPI", "123450", chips, true);
        listing("KOSDAQ", "123450", "다른 종목", true);
        tagged("1", "2026-12-24", "005930", "000660");
        tagged("2", "2026-12-23", "035420");
        tagged("3", "2026-12-22", "005930", "035420");
        tagged("4", "2026-12-21", "123450", "999999");
        tagged("5", "2026-12-20");
        return stocks;
    }

    private long sector(String code, String name) {
        return db.queryForObject("INSERT INTO sectors(code, name) VALUES (?, ?) RETURNING id", Long.class, code, name);
    }

    private long stock(String market, String symbol, long sector, boolean active) {
        return db.queryForObject("""
                INSERT INTO stocks(market, symbol, isin, name, stock_type, is_active, sector_id, sector_source_symbol,
                                   sector_basis, sector_as_of)
                VALUES (?, ?, 'KR0000000000', ?, 'COMMON', ?, ?, ?, 'TEST', '2026-12-24') RETURNING id
                """, Long.class, market, symbol, "종목 " + symbol, active, sector, symbol);
    }

    private void watch(MockHttpSession member, long stockId) {
        var account = (AccountSession) member.getAttribute(AccountSession.ATTRIBUTE);
        db.update("INSERT INTO watchlists(user_id, stock_id) VALUES (?, ?)", account.userId(), stockId);
    }

    private void tagged(String id, String date, String... symbols) {
        insert("PUBLISHER", id, 1, "NEWS", "예시신문", "기사 " + id, null, date, null, "본문", null, symbols);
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
