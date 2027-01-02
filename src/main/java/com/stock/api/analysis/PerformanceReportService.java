package com.stock.api.analysis;

import com.stock.api.account.AssetChangeReader;
import com.stock.api.analysis.AccountPerformance.AccountReturn;
import com.stock.api.analysis.AccountPerformance.BalanceDay;
import com.stock.api.analysis.RealizedPerformance.RealizedTotals;
import com.stock.api.analysis.RealizedPerformance.SaleAudit;
import com.stock.api.analysis.RealizedPerformance.SymbolContribution;
import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.kis.KisCredentials;
import com.stock.api.kis.KisProfiles;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.order.TradingReportHistory;
import com.stock.api.order.TradingReportHistory.UserBuyLimit;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile(KisProfiles.ACCOUNT)
class PerformanceReportService {
    record PerformanceReport(long accountId, String environment, LocalDate from, LocalDate to,
                             RealizedTotals realized, AccountReturn accountPerformance,
                             List<SymbolContribution> bySymbol, List<PerformanceDay> daily,
                             List<SaleAudit> sales, LimitCoverage limits, LossLimitUsage.Summary lossLimits) {}
    record PerformanceDay(LocalDate tradingDay, Instant historyCheckedAt, RealizedTotals realized,
                          BalanceDay balance,
                          @Schema(nullable = true, description = "회원 전체 매수 한도의 해당 일자 최종 기록")
                          UserBuyLimit userBuyLimit,
                          @Schema(nullable = true, description = "계좌별 손실 한도 사용률의 당일 최종·최대 관측값")
                          LossLimitUsage.Day lossLimit) {}
    enum LimitStatus { NO_RECORDS, FLAG_ONLY }
    record LimitCoverage(LimitStatus status, int recordedDays, int missingDays,
                         @Schema(nullable = true, description = "날짜별 최종 도달 표시가 참인 관측일 수")
                         Integer flaggedDays) {}

    private final AssetChangeReader assets;
    private final TradingReportHistory history;
    private final LossLimitService lossLimits;
    private final NavigableSet<LocalDate> sessions;

    PerformanceReportService(AssetChangeReader assets, TradingReportHistory history, KrxSessions calendar,
                             LossLimitService lossLimits) {
        this.assets = assets;
        this.history = history;
        this.lossLimits = lossLimits;
        this.sessions = new TreeSet<>(calendar.sessions().keySet());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PerformanceReport read(long user, long account, LocalDate from, LocalDate to) {
        // Validates the period and active account before reading any history. Keep all sources on one DB snapshot.
        var windows = assets.balances(user, account, from, to).stream()
                .collect(Collectors.toMap(w -> w.current().day(), w -> w));
        var period = history.read(new Binding(user, account), from, to);
        var observations = lossLimits.observedDays(account, from, to);
        var daily = new ArrayList<PerformanceDay>();
        var sales = new ArrayList<SaleAudit>();
        int recorded = 0;
        int flagged = 0;
        for (var day = from; !day.isAfter(to); day = day.plusDays(1)) {
            var activity = period.days().get(day);
            var window = windows.get(day);
            // Keep unexpected real data, but do not count a collected, empty weekend as a missing balance.
            if (!expectedSession(day) && window == null && !observations.containsKey(day) &&
                    (activity == null || activity.trades().isEmpty() && activity.fillsBySymbol().isEmpty())) continue;
            var ledger = RealizedPerformance.day(activity);
            sales.addAll(ledger.rows());
            var policy = period.limits().get(day);
            if (policy != null) {
                recorded++;
                if (policy.lossLimitReached()) flagged++;
            }
            daily.add(new PerformanceDay(day, activity == null ? null : activity.checkedAt(),
                    ledger.totals(), AccountPerformance.day(window), policy, observations.get(day)));
        }
        var realized = RealizedPerformance.period(sales, daily.stream().map(PerformanceDay::realized).toList());
        var accountReturn = AccountPerformance.period(daily.stream().map(d -> d.balance().performance()).toList());
        var coverage = new LimitCoverage(recorded == 0 ? LimitStatus.NO_RECORDS : LimitStatus.FLAG_ONLY,
                recorded, daily.size() - recorded, recorded == 0 ? null : flagged);
        return new PerformanceReport(account, KisCredentials.REAL, from, to, realized, accountReturn,
                RealizedPerformance.contributions(sales, realized), daily, sales, coverage,
                LossLimitUsage.summarize(daily.stream().map(PerformanceDay::tradingDay).toList(), observations));
    }

    private boolean expectedSession(LocalDate day) {
        if (!sessions.isEmpty() && !day.isBefore(sessions.first()) && !day.isAfter(sessions.last()))
            return sessions.contains(day);
        return day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY;
    }
}
