package com.stock.api.analysis;

import com.stock.api.account.AssetChangeReader.BalanceWindow;
import com.stock.api.account.AssetChangeReader.ComparisonStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static com.stock.api.analysis.RealizedPerformance.percent;
import static java.math.BigDecimal.ZERO;

/** Snapshot-to-snapshot performance, independent of the broker's realized sales. */
final class AccountPerformance {
    enum Gap {
        NO_TRADING_DAYS, SNAPSHOT_MISSING, NO_PREVIOUS_SNAPSHOT, SNAPSHOT_GAP, SNAPSHOT_UNCONFIRMED,
        CASH_FLOW_UNVERIFIED, FLOW_VALUATION_MISSING, NON_POSITIVE_BASE
    }
    record AccountReturn(BigDecimal openingAssetsKrw, BigDecimal closingAssetsKrw, BigDecimal netFlowKrw,
                         BigDecimal profitKrw, BigDecimal returnPct, Set<Gap> issues) {}
    record BalanceDay(LocalDate previousTradingDate, Instant fetchedAt, String snapshotStatus,
                      BigDecimal depositsKrw, BigDecimal withdrawalsKrw, AccountReturn performance) {}

    static BalanceDay day(BalanceWindow window) {
        if (window == null) {
            return new BalanceDay(null, null, null, null, null,
                    new AccountReturn(null, null, null, null, null, Set.of(Gap.SNAPSHOT_MISSING)));
        }
        var current = window.current();
        var prior = window.prior();
        var cash = window.cashFlow();
        var issues = EnumSet.noneOf(Gap.class);
        if (prior == null) issues.add(window.comparison() == ComparisonStatus.SNAPSHOT_GAP
                ? Gap.SNAPSHOT_GAP : Gap.NO_PREVIOUS_SNAPSHOT);
        if (!"CONFIRMED".equals(current.status()) || prior != null && !"CONFIRMED".equals(prior.status()))
            issues.add(Gap.SNAPSHOT_UNCONFIRMED);
        if (prior != null && cash.netFlowKrw() == null) issues.add(Gap.CASH_FLOW_UNVERIFIED);
        var pnl = issues.isEmpty() ? window.adjustedChange() : null;
        var opening = prior == null ? null : prior.assets();
        if (opening != null && opening.signum() <= 0) issues.add(Gap.NON_POSITIVE_BASE);
        // Even equal deposits and withdrawals can change exposure. No intraday NAV is stored in V26.
        if (cash.netFlowKrw() != null && (cash.depositsKrw().signum() > 0 || cash.withdrawalsKrw().signum() > 0))
            issues.add(Gap.FLOW_VALUATION_MISSING);
        var rate = issues.isEmpty() ? percent(pnl, opening) : null;
        return new BalanceDay(prior == null ? null : prior.day(), current.fetchedAt(), current.status(),
                cash.depositsKrw(), cash.withdrawalsKrw(), new AccountReturn(opening, current.assets(),
                cash.netFlowKrw(), pnl, rate, issues));
    }

    static AccountReturn period(List<AccountReturn> days) {
        if (days.isEmpty()) return new AccountReturn(null, null, null, null, null, Set.of(Gap.NO_TRADING_DAYS));
        var issues = EnumSet.noneOf(Gap.class);
        BigDecimal flow = ZERO;
        BigDecimal profit = ZERO;
        for (var day : days) {
            issues.addAll(day.issues());
            flow = flow == null || day.netFlowKrw() == null ? null : flow.add(day.netFlowKrw());
            profit = profit == null || day.profitKrw() == null ? null : profit.add(day.profitKrw());
        }
        var opening = days.getFirst().openingAssetsKrw();
        var closing = days.getLast().closingAssetsKrw();
        // With a complete no-flow chain, the daily growth factors telescope to closing / opening.
        var rate = issues.isEmpty() ? percent(closing.subtract(opening), opening) : null;
        return new AccountReturn(opening, closing, flow, profit, rate, issues);
    }
}
