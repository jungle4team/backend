package com.stock.api.market;

import com.stock.api.market.KisStockMaster.*;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Profile("!demo")
class StockMasterStore {
    static final class RejectedSnapshot extends RuntimeException {
        RejectedSnapshot(String message) { super(message); }
    }

    private final JdbcTemplate jdbc;
    private final StockSectors sectors;
    private final EtfProfiles etfs;

    StockMasterStore(JdbcTemplate jdbc, StockSectors sectors, EtfProfiles etfs) {
        this.jdbc = jdbc;
        this.sectors = sectors;
        this.etfs = etfs;
    }

    boolean currentSince(Instant cutoff) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT count(*) = 2 AND EXISTS (SELECT 1 FROM stocks WHERE is_active)
                FROM stock_master_syncs WHERE synced_at >= ?
                """, Boolean.class, cutoff.atOffset(ZoneOffset.UTC)));
    }

    // 다운로드는 트랜잭션 밖에서 끝낸다. 두 시장의 유효한 전체 목록만 한 번에 공개한다.
    @Transactional
    public void replace(Snapshot kospi, Snapshot kosdaq) {
        if (kospi.market() != Market.KOSPI || kosdaq.market() != Market.KOSDAQ) {
            throw new RejectedSnapshot("두 시장의 전체 스냅샷 필요");
        }
        jdbc.execute("LOCK TABLE stock_master_syncs IN EXCLUSIVE MODE");
        jdbc.execute("""
                CREATE TEMP TABLE stock_stage (
                    market text, symbol text, isin text, name text, stock_type text,
                    sector_code text, source_symbol text, basis text, needs_review boolean, as_of date,
                    PRIMARY KEY (market, symbol)
                ) ON COMMIT DROP
                """);
        for (var snapshot : List.of(kospi, kosdaq)) {
            String market = snapshot.market().name();
            boolean older = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM stock_master_syncs WHERE market = ? AND source_date > ?)
                    """, Boolean.class, market, snapshot.sourceDate()));
            if (older || snapshot.listings().isEmpty()) throw new RejectedSnapshot(market + " 이전 날짜 또는 빈 마스터");
            stage(snapshot);
        }
        // 전체 건수가 같더라도 기존 종목이 대량 누락되면 비활성화를 중단한다.
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM stocks s LEFT JOIN stock_stage t USING (market, symbol)
                    WHERE s.is_active GROUP BY s.market
                    HAVING count(*) >= 100 AND count(t.symbol) < count(*) * 0.90
                )
                """, Boolean.class))) throw new RejectedSnapshot("기존 종목 10% 초과 누락");

        sectors.names().forEach((code, name) -> jdbc.update("""
                INSERT INTO sectors(code, name) VALUES (?, ?)
                ON CONFLICT(code) DO UPDATE SET name = EXCLUDED.name WHERE sectors.name <> EXCLUDED.name
                """, code, name));
        jdbc.update("""
                INSERT INTO stocks AS s (market, symbol, isin, name, stock_type, sector_id,
                    sector_source_symbol, sector_basis, sector_needs_review, sector_as_of)
                SELECT t.market, t.symbol, t.isin, t.name, t.stock_type, c.id,
                    t.source_symbol, t.basis, t.needs_review, t.as_of
                FROM stock_stage t LEFT JOIN sectors c ON c.code = t.sector_code
                ON CONFLICT(market, symbol) DO UPDATE SET
                    isin = EXCLUDED.isin, name = EXCLUDED.name, stock_type = EXCLUDED.stock_type,
                    sector_id = EXCLUDED.sector_id, sector_source_symbol = EXCLUDED.sector_source_symbol,
                    sector_basis = EXCLUDED.sector_basis, sector_needs_review = EXCLUDED.sector_needs_review,
                    sector_as_of = EXCLUDED.sector_as_of, is_active = true, updated_at = now()
                WHERE NOT s.is_active OR
                    (s.isin,s.name,s.stock_type,s.sector_id,s.sector_source_symbol,s.sector_basis,s.sector_needs_review,s.sector_as_of)
                    IS DISTINCT FROM (EXCLUDED.isin,EXCLUDED.name,EXCLUDED.stock_type,EXCLUDED.sector_id,
                        EXCLUDED.sector_source_symbol,EXCLUDED.sector_basis,EXCLUDED.sector_needs_review,EXCLUDED.sector_as_of)
                """);
        jdbc.update("""
                UPDATE stocks s SET is_active = false, updated_at = now()
                WHERE is_active AND NOT EXISTS (
                    SELECT 1 FROM stock_stage t WHERE t.market = s.market AND t.symbol = s.symbol)
                """);
        for (var snapshot : List.of(kospi, kosdaq)) {
            jdbc.update("""
                    INSERT INTO stock_master_syncs(market, source_date, synced_at) VALUES (?, ?, now())
                    ON CONFLICT(market) DO UPDATE SET source_date = EXCLUDED.source_date, synced_at = now()
                    """, snapshot.market().name(), snapshot.sourceDate());
        }
        jdbc.execute("DROP TABLE pg_temp.stock_stage");
        syncEtfs();
    }

    // 당일 마스터가 이미 최신이어도 새로 배포된 분류표는 기동 시 반영한다.
    @Transactional
    public void refreshEtfs() {
        jdbc.execute("LOCK TABLE stock_master_syncs IN EXCLUSIVE MODE");
        syncEtfs();
    }

    private void syncEtfs() {
        jdbc.execute("""
                CREATE TEMP TABLE etf_stage (
                    symbol text PRIMARY KEY, isin text, name text, index_name text, multiplier numeric,
                    asset_type text, region text, strategy text, sector_code text, basis text,
                    needs_review boolean, as_of date
                ) ON COMMIT DROP
                """);
        jdbc.execute("INSERT INTO etf_stage VALUES (?,?,?,?,?,?,?,?,?,?,?,?)", (PreparedStatementCallback<int[]>) ps -> {
            for (var e : etfs.entries()) {
                ps.setString(1, e.symbol());
                ps.setString(2, e.isin());
                ps.setString(3, e.name());
                ps.setString(4, e.index());
                ps.setBigDecimal(5, e.multiplier());
                ps.setString(6, e.asset());
                ps.setString(7, e.region());
                ps.setString(8, e.strategy());
                ps.setString(9, e.sector());
                ps.setString(10, e.basis());
                ps.setBoolean(11, e.review());
                ps.setObject(12, e.asOf());
                ps.addBatch();
            }
            return ps.executeBatch();
        });
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM etf_stage t LEFT JOIN sectors c ON c.code = t.sector_code
                               WHERE t.sector_code IS NOT NULL AND c.id IS NULL)
                """, Boolean.class))) throw new RejectedSnapshot("ETF 섹터 코드가 DB에 없음");
        // 같은 시장·코드가 다른 유형으로 재사용돼도 stocks.id는 유지된다.
        jdbc.update("""
                DELETE FROM etf_profiles p USING stocks s
                WHERE p.stock_id = s.id AND s.is_active AND s.stock_type <> 'ETF'
                """);
        jdbc.update("""
                INSERT INTO etf_profiles AS p (stock_id, isin, listing_name, index_name, multiplier, asset_type,
                        region, strategy, sector_id, basis, needs_review, as_of)
                SELECT s.id, s.isin, s.name, t.index_name, t.multiplier, coalesce(t.asset_type,'UNKNOWN'),
                       coalesce(t.region,'UNKNOWN'), coalesce(t.strategy,'UNKNOWN'), c.id,
                       coalesce(t.basis,'UNMAPPED'), coalesce(t.needs_review,true), t.as_of
                FROM stocks s
                LEFT JOIN etf_stage t ON (t.symbol,t.isin,t.name) = (s.symbol,s.isin,s.name)
                LEFT JOIN sectors c ON c.code = t.sector_code
                WHERE s.stock_type='ETF' AND s.is_active
                ON CONFLICT(stock_id) DO UPDATE SET
                    isin=excluded.isin, listing_name=excluded.listing_name, index_name=excluded.index_name,
                    multiplier=excluded.multiplier, asset_type=excluded.asset_type, region=excluded.region,
                    strategy=excluded.strategy, sector_id=excluded.sector_id, basis=excluded.basis,
                    needs_review=excluded.needs_review, as_of=excluded.as_of
                WHERE p IS DISTINCT FROM excluded
                """);
        jdbc.execute("DROP TABLE pg_temp.etf_stage");
    }

    private void stage(Snapshot snapshot) {
        var market = snapshot.listings().stream().collect(Collectors.toMap(Listing::symbol, Function.identity()));
        String insert = "INSERT INTO stock_stage VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        jdbc.execute(insert, (PreparedStatementCallback<int[]>) ps -> {
            for (var stock : snapshot.listings()) {
                var mapping = sectors.lookup(stock, market);
                ps.setString(1, snapshot.market().name());
                ps.setString(2, stock.symbol());
                ps.setString(3, stock.isin());
                ps.setString(4, stock.name());
                ps.setString(5, stock.type().name());
                ps.setString(6, mapping == null ? null : mapping.code());
                ps.setString(7, mapping == null ? null : mapping.sourceSymbol());
                ps.setString(8, mapping == null ? null : mapping.basis());
                ps.setBoolean(9, mapping != null && mapping.needsReview());
                ps.setObject(10, mapping == null ? null : mapping.asOf());
                ps.addBatch();
            }
            return ps.executeBatch();
        });
    }
}
