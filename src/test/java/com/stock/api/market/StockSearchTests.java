package com.stock.api.market;

import static org.junit.jupiter.api.Assertions.*;
import static com.stock.api.market.KisStockMaster.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stock.api.market.model.MarketKey;
import com.stock.api.order.application.OrderDraft;
import com.stock.api.order.port.OrderGateway.Side;
import com.stock.api.order.port.OrderGateway.VirtualAccount;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class StockSearchTests {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired StockMasterStore store;
    @Autowired EtfProfiles etfs;
    @Autowired StockCatalog catalog;
    private static final LocalDate DATE = LocalDate.of(2026, 12, 26);
    private static final Listing SAMSUNG = new Listing("005930", "KR7005930003", "삼성전자", StockType.COMMON);
    private static final Snapshot KOSPI = new Snapshot(Market.KOSPI, DATE, List.of(SAMSUNG,
            new Listing("005935", "KR7005931001", "삼성전자우", StockType.PREFERRED),
            new Listing("069500", "KR7069500007", "KODEX 200", StockType.ETF)));
    private static final Snapshot KOSDAQ = new Snapshot(Market.KOSDAQ, DATE, List.of(
            new Listing("0001A0", "KR70001A0001", "덕양에너젠", StockType.COMMON)));

    @BeforeEach void useIsolatedTables() {
        // 앱이 사용하는 search_path에서 원본 구조를 찾고 이 트랜잭션만 임시 테이블을 사용한다.
        for (String name : List.of("sectors", "stocks", "stock_master_syncs", "etf_profiles")) {
            db.execute("CREATE TEMP TABLE " + name + " (LIKE " + name + " INCLUDING ALL) ON COMMIT DROP");
        }
    }

    @Test void catalogSymbolKeepsLeadingZerosAndLettersAcrossQuotesAndVirtualDrafts() {
        store.replace(KOSPI, KOSDAQ);
        var stock = catalog.search("덕양에너젠", 1).getFirst();
        assertEquals("KOSDAQ", stock.market());
        var key = new MarketKey(stock.symbol(), MarketKey.Venue.KRX, DATE);
        var terms = OrderDraft.Terms.validate(new OrderDraft.Terms(UUID.randomUUID(),
                key.symbol(), Side.BUY, 10000, 1));
        var order = terms.forAccount(new VirtualAccount(UUID.randomUUID()), key.tradingDay());
        assertEquals("0001A0", order.symbol());
    }

    @Test void emptyCatalogDistinguishesNotReadyFromNoMatch() throws Exception {
        mvc.perform(get("/api/stocks").param("query", "삼성")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @Test void holdingSectorsRequireExactlyOneActiveListing() {
        store.replace(KOSPI, KOSDAQ);
        var symbols = List.of("005930", "005935", "069500", "999999");
        var sectors = catalog.findHoldingSectors(symbols);
        assertEquals(2, sectors.size());
        assertEquals("반도체", sectors.get("005930").name());
        assertEquals("SEMICONDUCTOR", sectors.get("005935").code());
        assertTrue(catalog.findHoldingSectors(List.of()).isEmpty());
        db.update("INSERT INTO stocks(market, symbol, isin, name, stock_type) VALUES ('KOSDAQ', '005930', 'AB', '중복', 'OTHER')");
        db.update("UPDATE stocks SET is_active = false WHERE symbol = '005935'");
        assertTrue(catalog.findHoldingSectors(symbols).isEmpty());
    }

    @Test void matchesNamesAndCodesWithoutAnAccount() throws Exception {
        store.replace(KOSPI, KOSDAQ);
        mvc.perform(get("/api/stocks").param("query", "0001a0")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].symbol").value("0001A0"))
                .andExpect(jsonPath("$.data[0].name").value("덕양에너젠"))
                .andExpect(jsonPath("$.data[0].sector.basis").value("추정"))
                .andExpect(jsonPath("$.data[0].market").value("KOSDAQ"));
        mvc.perform(get("/api/stocks").param("query", " 삼성 전자 ").param("limit", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].symbol").value("005930"));
        mvc.perform(get("/api/stocks").param("query", "00593").param("limit", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[1].symbol").value("005935"));
        mvc.perform(get("/api/stocks").param("query", "00593").param("limit", "1").param("offset", "1"))
                .andExpect(jsonPath("$.data[0].symbol").value("005935"));
        mvc.perform(get("/api/stocks").param("query", "없는종목테스트")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(get("/api/stocks").param("query", "%")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test void filtersTypesAndUsesOnlySameIssuerSector() throws Exception {
        store.replace(KOSPI, KOSDAQ);
        mvc.perform(get("/api/stocks").param("stockType", "PREFERRED").param("sectorCode", "SEMICONDUCTOR"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].symbol").value("005935"))
                .andExpect(jsonPath("$.data[0].sector.name").value("반도체"))
                .andExpect(jsonPath("$.data[0].sector.sourceSymbol").value("005930"));
        mvc.perform(get("/api/stocks").param("market", "KOSPI").param("stockType", "ETF").param("query", "kodex200"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].symbol").value("069500"))
                .andExpect(jsonPath("$.data[0].stockType").value("ETF"))
                .andExpect(jsonPath("$.data[0].sector").value(org.hamcrest.Matchers.nullValue()));
        mvc.perform(get("/api/stocks").param("stockType", "ETF").param("sectorCode", "SEMICONDUCTOR"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    @Test void loadsEntireEtfSnapshotAndFiltersWithoutAccount() throws Exception {
        var listings = etfs.entries().stream()
                .map(e -> new Listing(e.symbol(), e.isin(), e.name(), StockType.ETF)).toList();
        assertTrue(listings.size() >= 1207);
        store.replace(new Snapshot(Market.KOSPI, DATE, listings), KOSDAQ);
        store.refreshEtfs();
        assertEquals("BATTERY", catalog.findHoldingSectors(List.of("305720")).get("305720").code());
        assertTrue(catalog.findHoldingSectors(List.of("069500", "284430")).isEmpty());
        assertEquals(listings.size(), db.queryForObject("SELECT count(*) FROM etf_profiles", Integer.class));
        assertEquals(etfs.entries().stream().filter(e -> e.sector() != null).count(),
                db.queryForObject("SELECT count(sector_id) FROM etf_profiles", Long.class));
        mvc.perform(get("/api/stocks").param("query", "069500"))
                .andExpect(jsonPath("$.data[0].etf.needsReview").value(false))
                .andExpect(jsonPath("$.data[0].sector").doesNotExist());
        mvc.perform(get("/api/stocks").param("query", "0007G0"))
                .andExpect(jsonPath("$.data[0].etf.needsReview").value(true))
                .andExpect(jsonPath("$.data[0].etf.basis").value("KIS_INDEX_NAME"))
                .andExpect(jsonPath("$.data[0].sector").doesNotExist());
        mvc.perform(get("/api/stocks").param("query", "252670"))
                .andExpect(jsonPath("$.data[0].etf.strategy").value("INVERSE_LEVERAGED"))
                .andExpect(jsonPath("$.data[0].etf.multiplier").value(-2.0));
        mvc.perform(get("/api/stocks").param("stockType", "ETF").param("sectorCode", "BATTERY").param("query", "305720"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].sector.name").value("2차전지"))
                .andExpect(jsonPath("$.data[0].etf.indexName").value("FnGuide 2차전지 산업 지수"))
                .andExpect(jsonPath("$.data[0].etf.assetType").value("EQUITY"));
        mvc.perform(get("/api/stocks").param("sectorCode", "SEMICONDUCTOR").param("query", "0192L0"))
                .andExpect(jsonPath("$.data[0].etf.strategy").value("LEVERAGED"))
                .andExpect(jsonPath("$.data[0].etf.multiplier").value(2.0));
        mvc.perform(get("/api/stocks").param("query", "114800"))
                .andExpect(jsonPath("$.data[0].etf.strategy").value("INVERSE"))
                .andExpect(jsonPath("$.data[0].etf.region").value("KR"));
        mvc.perform(get("/api/stocks").param("query", "441680"))
                .andExpect(jsonPath("$.data[0].etf.strategy").value("COVERED_CALL"));
        mvc.perform(get("/api/stocks").param("query", "284430"))
                .andExpect(jsonPath("$.data[0].etf.assetType").value("MIXED"))
                .andExpect(jsonPath("$.data[0].sector").doesNotExist());
    }

    @Test void missingChangedOrReusedEtfCannotInheritPreviousMapping() throws Exception {
        var known = new Listing("091160", "KR7091160002", "KODEX 반도체", StockType.ETF);
        var original = new Snapshot(Market.KOSPI, DATE, List.of(known));
        store.replace(original, KOSDAQ);
        assertEquals("SEMICONDUCTOR", catalog.findHoldingSectors(List.of("091160")).get("091160").code());
        db.update("UPDATE etf_profiles SET listing_name = '불일치'");
        assertTrue(catalog.findHoldingSectors(List.of("091160")).isEmpty());
        for (var changed : List.of(
                new Listing(known.symbol(), known.isin(), "이름 변경", StockType.ETF),
                new Listing(known.symbol(), "KR7091160001", known.name(), StockType.ETF),
                new Listing("9999A0", "KR79999A0000", "신규 반도체", StockType.ETF))) {
            store.replace(new Snapshot(Market.KOSPI, DATE, List.of(changed)), KOSDAQ);
            mvc.perform(get("/api/stocks").param("query", changed.symbol()))
                    .andExpect(jsonPath("$.data[0].etf.needsReview").value(true))
                    .andExpect(jsonPath("$.data[0].etf.basis").value("UNMAPPED"))
                    .andExpect(jsonPath("$.data[0].etf.multiplier").doesNotExist())
                    .andExpect(jsonPath("$.data[0].sector").doesNotExist());
            store.replace(original, KOSDAQ);
            mvc.perform(get("/api/stocks").param("query", known.symbol()))
                    .andExpect(jsonPath("$.data[0].sector.code").value("SEMICONDUCTOR"));
        }
    }

    @Test void removesEtfProfileWhenCodeIsReusedForCommonStock() throws Exception {
        var etf = new Listing("091160", "KR7091160002", "KODEX 반도체", StockType.ETF);
        var original = new Snapshot(Market.KOSPI, DATE, List.of(etf));
        store.replace(original, KOSDAQ);
        long id = db.queryForObject("SELECT id FROM stocks WHERE symbol='091160'", Long.class);
        String profiles = "SELECT count(*) FROM etf_profiles WHERE stock_id = ?";
        assertEquals(1, db.queryForObject(profiles, Integer.class, id));

        var common = new Listing(etf.symbol(), "KR7091160001", "일반주", StockType.COMMON);
        store.replace(new Snapshot(Market.KOSPI, DATE, List.of(common)), KOSDAQ);
        assertEquals(0, db.queryForObject(profiles, Integer.class, id));
        mvc.perform(get("/api/stocks").param("query", etf.symbol()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].id").value(id))
                .andExpect(jsonPath("$.data[0].stockType").value("COMMON"))
                .andExpect(jsonPath("$.data[0].etf").value(org.hamcrest.Matchers.nullValue()));

        store.replace(original, KOSDAQ);
        assertEquals(1, db.queryForObject(profiles, Integer.class, id));
        mvc.perform(get("/api/stocks").param("query", etf.symbol()))
                .andExpect(jsonPath("$.data[0].sector.code").value("SEMICONDUCTOR"));
    }

    @Test void refreshEtfsCleansExistingNonEtfProfileAndKeepsInactiveEtfHistory() {
        var etf = new Listing("091160", "KR7091160002", "KODEX 반도체", StockType.ETF);
        var inactive = new Listing("069500", "KR7069500007", "KODEX 200", StockType.ETF);
        store.replace(new Snapshot(Market.KOSPI, DATE, List.of(etf, inactive)), KOSDAQ);
        // 이전 버전에서 이미 유형이 바뀌었지만 프로필이 남은 상태를 재현한다.
        db.update("UPDATE stocks SET stock_type='COMMON' WHERE symbol='091160'");
        db.update("UPDATE stocks SET is_active=false WHERE symbol='069500'");
        store.refreshEtfs();
        assertEquals(List.of("069500"), db.queryForList("""
                SELECT s.symbol FROM etf_profiles p JOIN stocks s ON s.id = p.stock_id
                """, String.class));
    }

    @Test void refreshKeepsIdsAndHistoryAcrossRenameDelistingAndRelisting() throws Exception {
        store.replace(KOSPI, KOSDAQ);
        String idSql = "SELECT id FROM stocks WHERE symbol = '005935'";
        long id = db.queryForObject(idSql, Long.class);
        store.replace(new Snapshot(Market.KOSPI, DATE, List.of(
                new Listing("005930", SAMSUNG.isin(), "변경이름", StockType.COMMON))), KOSDAQ);
        assertEquals(id, db.queryForObject(idSql, Long.class));
        assertFalse(db.queryForObject("SELECT is_active FROM stocks WHERE id=?", Boolean.class, id));
        mvc.perform(get("/api/stocks").param("query", "005935")).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(get("/api/stocks").param("query", "변경이름")).andExpect(jsonPath("$.data[0].symbol").value("005930"));
        store.replace(KOSPI, KOSDAQ);
        store.replace(KOSPI, KOSDAQ);
        assertEquals(id, db.queryForObject(idSql, Long.class));
        assertEquals(4, db.queryForObject("SELECT count(*) FROM stocks WHERE is_active", Integer.class));
    }

    @Test void rejectsOlderSecondMarketBeforeChangingAnyStock() {
        store.replace(KOSPI, KOSDAQ);
        var old = new Snapshot(Market.KOSDAQ, DATE.minusDays(1), KOSDAQ.listings());
        assertThrows(StockMasterStore.RejectedSnapshot.class,
                () -> store.replace(new Snapshot(Market.KOSPI, DATE, List.of(SAMSUNG)), old));
        assertEquals(4, db.queryForObject("SELECT count(*) FROM stocks WHERE is_active", Integer.class));
    }

    @Test void guardsAgainstMassRemoval() {
        store.replace(KOSPI, KOSDAQ);
        db.execute("""
                INSERT INTO stocks(market,symbol,isin,name,stock_type)
                SELECT 'KOSPI', n::text, 'KR7000000000', '기존', 'COMMON' FROM generate_series(100000,100099) n
                """);
        assertThrows(StockMasterStore.RejectedSnapshot.class, () -> store.replace(KOSPI, KOSDAQ));
        assertEquals(104, db.queryForObject("SELECT count(*) FROM stocks WHERE is_active", Integer.class));
    }

    @Test void rejectsMissingOrInvalidQueries() throws Exception {
        mvc.perform(get("/api/stocks")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/stocks").param("stockType", "ETN")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/stocks").param("market", "NXT")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/stocks").param("sectorCode", "bad%")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/stocks").param("stockType", "ETF").param("offset", "-1")).andExpect(status().isBadRequest());
        for (String query : new String[]{" ", "a".repeat(101)}) {
            mvc.perform(get("/api/stocks").param("query", query)).andExpect(status().isBadRequest());
        }
        for (String limit : new String[]{"0", "101", "x"}) {
            mvc.perform(get("/api/stocks").param("query", "삼성").param("limit", limit))
                    .andExpect(status().isBadRequest());
        }
    }
}
