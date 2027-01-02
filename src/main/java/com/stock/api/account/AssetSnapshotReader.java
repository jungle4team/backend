package com.stock.api.account;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.kis.KisCredentials;
import com.stock.api.kis.KisProfiles;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile(KisProfiles.ACCOUNT)
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class AssetSnapshotReader {
    record AssetSnapshotList(long accountId, String environment, LocalDate from, LocalDate to,
                             List<AssetSnapshotSummary> snapshots) {}
    record AssetSnapshotDetail(long accountId, String environment, AssetSnapshotSummary summary,
                               List<AssetSnapshotPosition> positions) {}
    record AssetSnapshotSummary(
            LocalDate tradingDate, BigDecimal totalAssetsKrw,
            @Schema(nullable = true, description = "순자산금액. 미제공 시 null") BigDecimal netAssetsKrw,
            BigDecimal depositKrw, BigDecimal d2EstimatedDepositKrw, BigDecimal holdingsValueKrw,
            BigDecimal totalPurchaseAmountKrw, BigDecimal evaluationPnlKrw,
            @Schema(nullable = true, description = "평가 기준 시각. 미확인 시 null") Instant valuationAt,
            @Schema(description = "잔고 조회 완료 시각") Instant fetchedAt,
            @Schema(description = "계좌 요약과 종목 합계 대조 결과",
                    allowableValues = {"PENDING", "CONFIRMED", "MISMATCH"}) String status) {}
    record AssetSnapshotPosition(
            @Schema(nullable = true, description = "저장 당시 종목을 연결하지 못한 경우 null") Long stockId,
            String symbol, long quantity, BigDecimal averagePriceKrw, BigDecimal purchaseAmountKrw,
            @Schema(description = "잔고 조회 당시 평가단가") BigDecimal valuationPriceKrw,
            BigDecimal evaluationAmountKrw, BigDecimal evaluationPnlKrw) {}

    private final JdbcTemplate db;
    private final KisAccountResolver accounts;

    AssetSnapshotReader(JdbcTemplate db, KisAccountResolver accounts) {
        this.db = db;
        this.accounts = accounts;
    }

    public AssetSnapshotList list(long userId, long accountId, LocalDate from, LocalDate to) {
        return new AssetSnapshotList(accountId, KisCredentials.REAL, from, to,
                summaries(userId, accountId, from, to));
    }

    public AssetSnapshotDetail detail(long userId, long accountId, LocalDate day) {
        var rows = summaries(userId, accountId, day, day);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);

        // 종목 마스터가 바뀌어도 미연결 종목과 당시 코드를 그대로 반환한다.
        var positions = db.query("""
                SELECT p.stock_id, p.symbol, p.quantity, p.average_price_krw, p.purchase_amount_krw,
                       p.valuation_price_krw, p.evaluation_amount_krw, p.evaluation_pnl_krw
                FROM asset_snapshot_positions p JOIN asset_snapshots s ON s.id = p.asset_snapshot_id
                WHERE s.broker_account_id = ? AND s.trading_date = ?
                ORDER BY p.symbol
                """, (rs, i) -> new AssetSnapshotPosition(rs.getObject("stock_id", Long.class),
                rs.getString("symbol"), rs.getLong("quantity"), rs.getBigDecimal("average_price_krw"),
                rs.getBigDecimal("purchase_amount_krw"), rs.getBigDecimal("valuation_price_krw"),
                rs.getBigDecimal("evaluation_amount_krw"), rs.getBigDecimal("evaluation_pnl_krw")), accountId, day);
        return new AssetSnapshotDetail(accountId, KisCredentials.REAL, rows.getFirst(), positions);
    }

    private List<AssetSnapshotSummary> summaries(long userId, long accountId, LocalDate from, LocalDate to) {
        if (from.getYear() < 1000 || from.isAfter(to) || to.isAfter(LocalDate.now(AssetSnapshotJob.SEOUL))
                || ChronoUnit.DAYS.between(from, to) >= 366) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (!accounts.active(userId, accountId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return db.query("""
                SELECT trading_date, total_assets_krw, net_assets_krw, deposit_krw, d2_estimated_deposit_krw,
                       holdings_value_krw, purchase_amount_krw, evaluation_pnl_krw, valuation_at, fetched_at, status
                FROM asset_snapshots
                WHERE broker_account_id = ? AND trading_date BETWEEN ? AND ?
                ORDER BY trading_date
                """, (rs, i) -> {
            var valuation = rs.getObject("valuation_at", OffsetDateTime.class);
            return new AssetSnapshotSummary(rs.getObject("trading_date", LocalDate.class),
                    rs.getBigDecimal("total_assets_krw"), rs.getBigDecimal("net_assets_krw"),
                    rs.getBigDecimal("deposit_krw"), rs.getBigDecimal("d2_estimated_deposit_krw"),
                    rs.getBigDecimal("holdings_value_krw"), rs.getBigDecimal("purchase_amount_krw"),
                    rs.getBigDecimal("evaluation_pnl_krw"), valuation == null ? null : valuation.toInstant(),
                    rs.getObject("fetched_at", OffsetDateTime.class).toInstant(), rs.getString("status"));
        }, accountId, from, to);
    }
}
