package com.stock.api.market;

import com.stock.api.market.KisStockMaster.Market;
import com.stock.api.market.KisStockMaster.StockType;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class StockCatalog {
    public record Sector(String code, String name, String sourceSymbol, String basis,
                         boolean needsReview, LocalDate asOf) {}
    public record Stock(long id, String symbol, String name, String market, String stockType, String currency,
                        @Schema(description = "ETF 또는 미분류 종목은 null") Sector sector) {}

    private final NamedParameterJdbcTemplate jdbc;

    StockCatalog(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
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
                           upper(replace(s.name, ' ', '')) AS normalized, upper(:term) AS term
                    FROM stocks s LEFT JOIN sectors c ON c.id = s.sector_id
                    WHERE s.is_active AND (:market = '' OR s.market = :market)
                      AND (:type = '' OR s.stock_type = :type) AND (:sector = '' OR c.code = :sector)
                )
                SELECT * FROM matches
                WHERE strpos(symbol, term) > 0 OR strpos(normalized, term) > 0
                ORDER BY CASE WHEN symbol = term OR normalized = term THEN 0
                              WHEN starts_with(symbol, term) OR starts_with(normalized, term) THEN 1
                              ELSE 2 END, symbol, market
                LIMIT :limit OFFSET :offset
                """, params, (rs, i) -> new Stock(rs.getLong("id"), rs.getString("symbol"), rs.getString("name"),
                rs.getString("market"), rs.getString("stock_type"), rs.getString("currency"),
                rs.getString("sector_code") == null ? null : new Sector(rs.getString("sector_code"),
                        rs.getString("sector_name"), rs.getString("sector_source_symbol"), rs.getString("sector_basis"),
                        rs.getBoolean("sector_needs_review"), rs.getObject("sector_as_of", LocalDate.class))));
        if (results.isEmpty() && !Boolean.TRUE.equals(jdbc.getJdbcTemplate().queryForObject(
                "SELECT EXISTS (SELECT 1 FROM stocks WHERE is_active)", Boolean.class))) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        return results;
    }
}
