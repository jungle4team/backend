package com.stock.api.account;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.kis.KisCredentials;
import com.stock.api.kis.KisPeriodProfit.ProfitTotals;
import com.stock.api.kis.KisProfiles;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.order.TradingHistoryStore;
import com.stock.api.order.TradingHistoryStore.DailyActivity;
import com.stock.api.order.TradingHistoryStore.OrderFills;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile(KisProfiles.ACCOUNT)
public class AssetChangeReader {
    record AssetChanges(long accountId, String environment, LocalDate from, LocalDate to,
                        List<DailyAssetChange> changes) {}
    public enum ComparisonStatus { AVAILABLE, NO_PREVIOUS_SNAPSHOT, SNAPSHOT_GAP }
    enum TradeStatus { UNCOLLECTED, NO_TRADES, REPORTED, INCOMPLETE }
    record DailyAssetChange(
            LocalDate tradingDate, Instant fetchedAt, String snapshotStatus, BigDecimal totalAssetsKrw,
            ComparisonStatus comparisonStatus,
            @Schema(nullable = true) LocalDate previousTradingDate,
            @Schema(nullable = true) String previousSnapshotStatus,
            @Schema(nullable = true) BigDecimal previousTotalAssetsKrw,
            @Schema(nullable = true) BigDecimal totalAssetsChangeKrw,
            @Schema(nullable = true, description = "두 잔고의 평가손익 차이. 매도로 사라진 평가손익도 포함")
            BigDecimal evaluationPnlChangeKrw,
            TradeStatus tradeStatus,
            @Schema(nullable = true, description = "체결 수량이 있는 주문의 누계. 미수집 또는 체결 행 없음은 null")
            OrderFills orderFills,
            @Schema(nullable = true, description = "해당 거래일의 증권사 매매손익 합계. 미제공 시 null") ProfitTotals trades,
            CashFlowLedger.CashFlow cashFlow,
            @Schema(nullable = true, description = "총자산 차액에서 확인된 순입금만 제외한 변동액")
            BigDecimal changeExcludingCashFlowKrw,
            @Schema(nullable = true, description = "입출금 제외 변동액에서 평가손익 변화와 실현손익을 뺀 잔차")
            BigDecimal unexplainedChangeKrw) {}

    public record Snapshot(LocalDate day, Instant fetchedAt, String status, BigDecimal assets,
                           BigDecimal evaluationPnl) {}
    public record BalanceWindow(Snapshot current, Snapshot prior, ComparisonStatus comparison,
                                CashFlowLedger.CashFlow cashFlow) {
        public BigDecimal adjustedChange() {
            return prior == null || cashFlow.netFlowKrw() == null ? null
                    : current.assets().subtract(prior.assets()).subtract(cashFlow.netFlowKrw());
        }
    }

    private final JdbcTemplate db;
    private final KisAccountResolver accounts;
    private final TradingHistoryStore history;
    private final CashFlowLedger cashFlows;
    private final NavigableSet<LocalDate> sessions;

    AssetChangeReader(JdbcTemplate db, KisAccountResolver accounts, TradingHistoryStore history,
                      CashFlowLedger cashFlows, KrxSessions calendar) {
        this.db = db;
        this.accounts = accounts;
        this.history = history;
        this.cashFlows = cashFlows;
        this.sessions = new TreeSet<>(calendar.sessions().keySet());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AssetChanges read(long userId, long accountId, LocalDate from, LocalDate to) {
        var windows = balances(userId, accountId, from, to);
        if (windows.isEmpty()) return new AssetChanges(accountId, KisCredentials.REAL, from, to, List.of());
        var trades = history.dailyActivity(accountId, from, to);
        var changes = windows.stream().map(w -> compare(w, trades.get(w.current().day()))).toList();
        return new AssetChanges(accountId, KisCredentials.REAL, from, to, changes);
    }

    /** Check the full requested range before either view can read stored data, even for empty periods. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<BalanceWindow> balances(long userId, long accountId, LocalDate from, LocalDate to) {
        if (from.getYear() < 1000 || from.isAfter(to) || to.isAfter(LocalDate.now(AssetSnapshotJob.SEOUL))
                || ChronoUnit.DAYS.between(from, to) >= 366) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        accounts.historyScope(new KisAccountResolver.Binding(userId, accountId), false).require(from);

        // 요청 첫날도 비교할 수 있도록 같은 계좌의 직전 기록을 한 건 더 읽는다.
        var snapshots = db.query("""
                SELECT trading_date, fetched_at, status, total_assets_krw, evaluation_pnl_krw
                FROM asset_snapshots
                WHERE broker_account_id = ? AND trading_date BETWEEN
                    COALESCE((SELECT max(trading_date) FROM asset_snapshots
                              WHERE broker_account_id = ? AND trading_date < ?), ?) AND ?
                ORDER BY trading_date
                """, (rs, i) -> new Snapshot(rs.getObject("trading_date", LocalDate.class),
                rs.getTimestamp("fetched_at").toInstant(), rs.getString("status"),
                rs.getBigDecimal("total_assets_krw"), rs.getBigDecimal("evaluation_pnl_krw")),
                accountId, accountId, from, from, to);
        if (snapshots.isEmpty() || snapshots.getLast().day().isBefore(from)) return List.of();

        var flows = cashFlows.read(accountId, from, to);
        var windows = new ArrayList<BalanceWindow>();
        Snapshot previous = null;
        for (var current : snapshots) {
            if (!current.day().isBefore(from)) {
                ComparisonStatus comparison = previous == null ? ComparisonStatus.NO_PREVIOUS_SNAPSHOT
                        : consecutive(previous.day(), current.day()) ? ComparisonStatus.AVAILABLE
                        : ComparisonStatus.SNAPSHOT_GAP;
                var prior = comparison == ComparisonStatus.AVAILABLE ? previous : null;
                var flow = flows.get(current.day());
                var cash = prior != null && flow != null && flow.previousDay().equals(prior.day())
                        ? flow.totals() : CashFlowLedger.CashFlow.unverified();
                windows.add(new BalanceWindow(current, prior, comparison, cash));
            }
            previous = current;
        }
        return List.copyOf(windows);
    }

    private boolean consecutive(LocalDate previous, LocalDate current) {
        if (sessions.contains(previous) && sessions.contains(current))
            return previous.equals(sessions.lower(current));
        // 시간표 밖에서는 주말 외의 공백을 휴장일로 추정하지 않는다.
        var expected = current.minusDays(1);
        while (expected.getDayOfWeek() == DayOfWeek.SATURDAY || expected.getDayOfWeek() == DayOfWeek.SUNDAY)
            expected = expected.minusDays(1);
        return previous.equals(expected);
    }

    private static DailyAssetChange compare(BalanceWindow window, DailyActivity activity) {
        var current = window.current();
        var prior = window.prior();
        var comparison = window.comparison();
        var cash = window.cashFlow();
        var trades = activity == null ? null : activity.profits();
        var status = tradeStatus(activity);
        var delta = prior == null ? null : current.assets().subtract(prior.assets());
        var evaluation = prior == null ? null : current.evaluationPnl().subtract(prior.evaluationPnl());
        var adjusted = window.adjustedChange();
        // 매매대금은 자산 구성의 변화다. 증권사 실현손익에서 수수료·세금을 다시 빼지 않는다.
        var residual = adjusted == null || status == TradeStatus.UNCOLLECTED || status == TradeStatus.INCOMPLETE ? null
                : adjusted.subtract(evaluation).subtract(BigDecimal.valueOf(trades.realizedProfitKrw()));
        return new DailyAssetChange(current.day(), current.fetchedAt(), current.status(), current.assets(),
                comparison, prior == null ? null : prior.day(), prior == null ? null : prior.status(),
                prior == null ? null : prior.assets(), delta, evaluation, status, activity == null ? null : activity.fills(), trades,
                cash, adjusted, residual);
    }

    private static TradeStatus tradeStatus(DailyActivity activity) {
        if (activity == null) return TradeStatus.UNCOLLECTED;
        var trades = activity.profits();
        if (trades == null || trades.realizedProfitKrw() == null
                || (activity.fills() != null && !activity.fills().agreesWith(trades))) return TradeStatus.INCOMPLETE;
        if (trades.buyQuantity() == 0 && trades.sellQuantity() == 0) return TradeStatus.NO_TRADES;
        return TradeStatus.REPORTED;
    }
}
