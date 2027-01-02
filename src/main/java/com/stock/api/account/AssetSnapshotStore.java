package com.stock.api.account;

import com.stock.api.account.BalanceService.BalanceResponse;
import com.stock.api.kis.KisBalanceClient.Holding;
import com.stock.api.kis.KisCredentials;
import com.stock.api.market.StockCatalog;
import com.stock.api.kis.KisProfiles;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile(KisProfiles.ACCOUNT)
class AssetSnapshotStore {
    private static final Logger log = LoggerFactory.getLogger(AssetSnapshotStore.class);
    private final JdbcTemplate db;
    private final StockCatalog stocks;

    AssetSnapshotStore(JdbcTemplate db, StockCatalog stocks) {
        this.db = db;
        this.stocks = stocks;
    }

    Set<Long> capturedAccounts(LocalDate day) {
        return Set.copyOf(db.queryForList(
                "SELECT broker_account_id FROM asset_snapshots WHERE trading_date = ?", Long.class, day));
    }

    /** 한투 조회를 마친 뒤 계좌별로 짧은 트랜잭션을 연다. 먼저 저장된 관측값은 유지한다. */
    @Transactional
    public void save(long accountId, LocalDate day, BalanceResponse balance) {
        if (accountId != balance.accountId() || !KisCredentials.REAL.equals(balance.environment())
                || !day.equals(balance.fetchedAt().atZone(AssetSnapshotJob.SEOUL).toLocalDate()))
            throw new IllegalArgumentException("Unexpected balance identity or date");

        var holdings = balance.holdings();
        var mismatches = new ArrayList<String>();
        if (sum(holdings, Holding::purchaseAmountKrw).compareTo(balance.totalPurchaseAmountKrw()) != 0)
            mismatches.add("purchase_amount_krw");
        if (sum(holdings, Holding::evaluationAmountKrw).compareTo(balance.holdingsValueKrw()) != 0)
            mismatches.add("holdings_value_krw");
        if (sum(holdings, Holding::evaluationPnlKrw).compareTo(balance.evaluationPnlKrw()) != 0)
            mismatches.add("evaluation_pnl_krw");

        var ids = db.queryForList("""
                INSERT INTO asset_snapshots (broker_account_id, trading_date, total_assets_krw, net_assets_krw,
                    deposit_krw, d2_estimated_deposit_krw, holdings_value_krw, purchase_amount_krw,
                    evaluation_pnl_krw, fetched_at, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (broker_account_id, trading_date) DO NOTHING RETURNING id
                """, Long.class, accountId, day, balance.totalAssetsKrw(), balance.netAssetsKrw(),
                balance.depositKrw(), balance.d2EstimatedDepositKrw(), balance.holdingsValueKrw(),
                balance.totalPurchaseAmountKrw(), balance.evaluationPnlKrw(), balance.fetchedAt().atOffset(ZoneOffset.UTC),
                mismatches.isEmpty() ? "CONFIRMED" : "MISMATCH");
        if (ids.isEmpty()) return;
        long id = ids.getFirst();
        if (!holdings.isEmpty()) {
            var stockIds = stocks.findUnambiguousActiveIds(holdings.stream().map(Holding::symbol).toList());
            db.batchUpdate("""
                    INSERT INTO asset_snapshot_positions (asset_snapshot_id, stock_id, symbol, quantity,
                        average_price_krw, purchase_amount_krw, valuation_price_krw, evaluation_amount_krw,
                        evaluation_pnl_krw)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, holdings.stream().map(h -> new Object[] {
                    id, stockIds.get(h.symbol()), h.symbol(), h.quantity(), h.averagePriceKrw(),
                    h.purchaseAmountKrw(), h.currentPriceKrw(), h.evaluationAmountKrw(), h.evaluationPnlKrw()
            }).toList());
        }
        if (!mismatches.isEmpty())
            log.warn("장마감 종목 합계 불일치 snapshotId={} fields={}", id, mismatches);
    }

    private static BigDecimal sum(List<Holding> holdings, Function<Holding, BigDecimal> amount) {
        return holdings.stream().map(amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
