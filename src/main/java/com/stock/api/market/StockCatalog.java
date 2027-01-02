package com.stock.api.market;

import com.stock.api.market.KisStockMaster.Market;
import com.stock.api.market.KisStockMaster.StockType;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("!demo")
public class StockCatalog {
    public record Sector(String code, String name, String sourceSymbol, String basis,
                         boolean needsReview, LocalDate asOf) {}
    public record EtfProfile(String indexName, BigDecimal multiplier, String assetType, String region,
                             String strategy, String basis, boolean needsReview, LocalDate asOf) {}
    public record Stock(long id, String symbol, String name, String market, String stockType, String currency,
                        @Schema(description = "단일 섹터가 없거나 미분류인 경우 null") Sector sector,
                        @Schema(description = "ETF 분류표 정보. 신규·변경 종목은 UNMAPPED, 일반 종목은 null") EtfProfile etf) {}

    private final NamedParameterJdbcTemplate jdbc;

    StockCatalog(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 시장 구분이 없는 잔고 응답은 종목코드가 하나의 활성 종목을 가리킬 때만 연결한다. */
    public Map<String, Long> findUnambiguousActiveIds(List<String> symbols) {
        if (symbols.isEmpty()) return Map.of();
        var ids = new HashMap<String, Long>();
        jdbc.query("""
                SELECT symbol, min(id) FROM stocks
                WHERE is_active AND symbol IN (:symbols)
                GROUP BY symbol HAVING count(*) = 1
                """, Map.of("symbols", symbols), rs -> {
            ids.put(rs.getString(1), rs.getLong(2));
        });
        return ids;
    }

    public record Listing(String name, String sectorName) {}

    /** 표시용 종목명과 업종. 시장 구분 없이 받은 코드는 활성 종목 하나를 가리킬 때만 반환한다. */
    public Map<String, Listing> findUnambiguousActiveListings(Collection<String> symbols) {
        if (symbols.isEmpty()) return Map.of();
        var listings = new HashMap<String, Listing>();
        jdbc.query("""
                SELECT s.symbol, min(s.name), min(c.name) FROM stocks s
                LEFT JOIN etf_profiles e ON s.stock_type = 'ETF' AND e.stock_id = s.id
                    AND e.isin = s.isin AND e.listing_name = s.name
                LEFT JOIN sectors c ON c.id = coalesce(s.sector_id, e.sector_id)
                WHERE s.is_active AND s.symbol IN (:symbols)
                GROUP BY s.symbol HAVING count(*) = 1
                """, Map.of("symbols", symbols), rs -> {
            listings.put(rs.getString(1), new Listing(rs.getString(2), rs.getString(3)));
        });
        return listings;
    }

    /** 업종 이름에 속한 종목코드. findUnambiguousActiveListings가 그 업종으로 표시하는 코드와 같다. */
    public List<String> findUnambiguousActiveSymbolsBySector(String sectorName) {
        return jdbc.queryForList("""
                SELECT s.symbol FROM stocks s
                LEFT JOIN etf_profiles e ON s.stock_type = 'ETF' AND e.stock_id = s.id
                    AND e.isin = s.isin AND e.listing_name = s.name
                LEFT JOIN sectors c ON c.id = coalesce(s.sector_id, e.sector_id)
                WHERE s.is_active
                GROUP BY s.symbol HAVING count(*) = 1 AND min(c.name) = :sector
                """, Map.of("sector", sectorName), String.class);
    }

    /** 시장을 모르는 잔고 종목은 활성 후보가 하나일 때만 분류한다. ETF는 현재 상장 정보까지 일치해야 한다. */
    public Map<String, Sector> findHoldingSectors(Collection<String> symbols) {
        if (symbols.isEmpty()) return Map.of();
        var sectors = new HashMap<String, Sector>();
        jdbc.query("""
                WITH unique_stocks AS (
                    SELECT min(id) AS id FROM stocks
                    WHERE is_active AND symbol IN (:symbols)
                    GROUP BY symbol HAVING count(*) = 1
                )
                SELECT s.symbol, c.code, c.name, coalesce(s.sector_source_symbol, s.symbol) AS source_symbol,
                       coalesce(s.sector_basis, e.basis) AS basis, coalesce(e.needs_review, s.sector_needs_review) AS review,
                       coalesce(s.sector_as_of, e.as_of) AS as_of
                FROM unique_stocks u JOIN stocks s ON s.id = u.id
                LEFT JOIN etf_profiles e ON s.stock_type = 'ETF' AND e.stock_id = s.id
                    AND e.isin = s.isin AND e.listing_name = s.name
                JOIN sectors c ON c.id = coalesce(s.sector_id, e.sector_id)
                """, Map.of("symbols", symbols), rs -> {
            sectors.put(rs.getString("symbol"), new Sector(rs.getString("code"), rs.getString("name"),
                    rs.getString("source_symbol"), rs.getString("basis"), rs.getBoolean("review"),
                    rs.getObject("as_of", LocalDate.class)));
        });
        return Map.copyOf(sectors);
    }

    public List<Stock> search(String query, int limit) {
        return search(query, limit, 0, null, null, null);
    }

    List<Stock> search(String query, int limit, int offset, Market market, StockType type, String sectorCode) {
        if (query == null && market == null && type == null && sectorCode == null
                || query != null && (query.isBlank() || query.length() > 100 || query.indexOf(0) >= 0)
                || sectorCode != null && !sectorCode.matches("[A-Z_]{1,64}")
                || limit < 1 || limit > 100 || offset < 0) throw new IllegalArgumentException("검색 조건을 확인하세요.");

        var params = Map.of("term", query == null ? "" : query.strip().replace(" ", ""),
                "market", market == null ? "" : market.name(), "type", type == null ? "" : type.name(),
                "sector", sectorCode == null ? "" : sectorCode, "limit", limit, "offset", offset);
        var results = jdbc.query("""
                WITH matches AS (
                    SELECT s.*, c.code AS sector_code, c.name AS sector_name,
                           e.index_name, e.multiplier, e.asset_type, e.region, e.strategy,
                           e.basis AS etf_basis, e.needs_review AS etf_review, e.as_of AS etf_date,
                           upper(replace(s.name, ' ', '')) AS normalized, upper(:term) AS term
                    FROM stocks s
                    LEFT JOIN etf_profiles e ON s.stock_type = 'ETF' AND e.stock_id = s.id
                        AND e.isin = s.isin AND e.listing_name = s.name
                    LEFT JOIN sectors c ON c.id = coalesce(s.sector_id, e.sector_id)
                    WHERE s.is_active AND (:market = '' OR s.market = :market)
                      AND (:type = '' OR s.stock_type = :type) AND (:sector = '' OR c.code = :sector)
                )
                SELECT * FROM matches
                WHERE strpos(symbol, term) > 0 OR strpos(normalized, term) > 0
                ORDER BY CASE WHEN symbol = term OR normalized = term THEN 0
                              WHEN starts_with(symbol, term) OR starts_with(normalized, term) THEN 1
                              ELSE 2 END, symbol, market
                LIMIT :limit OFFSET :offset
                """, params, (rs, i) -> {
            var etf = rs.getString("etf_basis") == null ? null : new EtfProfile(rs.getString("index_name"),
                    rs.getBigDecimal("multiplier"), rs.getString("asset_type"), rs.getString("region"),
                    rs.getString("strategy"), rs.getString("etf_basis"), rs.getBoolean("etf_review"),
                    rs.getObject("etf_date", LocalDate.class));
            var sector = rs.getString("sector_code") == null ? null : new Sector(rs.getString("sector_code"),
                    rs.getString("sector_name"), etf == null ? rs.getString("sector_source_symbol") : rs.getString("symbol"),
                    etf == null ? rs.getString("sector_basis") : etf.basis(),
                    etf == null ? rs.getBoolean("sector_needs_review") : etf.needsReview(),
                    etf == null ? rs.getObject("sector_as_of", LocalDate.class) : etf.asOf());
            return new Stock(rs.getLong("id"), rs.getString("symbol"), rs.getString("name"),
                    rs.getString("market"), rs.getString("stock_type"), rs.getString("currency"), sector, etf);
        });
        if (results.isEmpty() && !Boolean.TRUE.equals(jdbc.getJdbcTemplate().queryForObject(
                "SELECT EXISTS (SELECT 1 FROM stocks WHERE is_active)", Boolean.class))) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        return results;
    }
}
