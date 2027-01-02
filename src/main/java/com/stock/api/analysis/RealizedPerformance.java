package com.stock.api.analysis;

import com.stock.api.kis.KisPeriodProfit;
import com.stock.api.kis.KisPeriodProfit.Trade;
import com.stock.api.order.TradingHistoryStore.ReportDay;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

import static java.math.BigDecimal.ZERO;
import static java.math.BigDecimal.valueOf;

/** One sale is one broker trade row, not one receipt. Never join profits to each partial fill. */
final class RealizedPerformance {
    enum Problem {
        HISTORY_MISSING, ORDER_MISMATCH, PROFIT_MISSING, BASIS_MISSING, COSTS_MISSING,
        MIXED_SIDE_COSTS, NON_CASH_TRADE, PROFIT_MISMATCH, NO_SALES
    }
    enum CostCheck { REPORTED_NET, REPORTED_GROSS, ZERO_COST }
    record SaleAudit(LocalDate tradingDay, String symbol, String name, String tradeType, LocalDate loanDate,
                     long sellQuantity, long sellAmountKrw, BigDecimal purchasePriceKrw, BigDecimal costBasisKrw,
                     Long reportedProfitKrw, Long feeKrw, Long taxKrw, CostCheck costCheck,
                     BigDecimal netProfitKrw, Set<Problem> issues) {}
    record RealizedTotals(int saleRowCount, BigDecimal costBasisKrw, BigDecimal netProfitKrw,
                          @Schema(description = "검증한 순실현손익 ÷ 매도분 원가 합계 × 100")
                          BigDecimal returnPct, Set<Problem> issues) {}
    record SymbolContribution(String symbol, String name, RealizedTotals realized,
                              @Schema(description = "종목 순실현손익 ÷ 전체 매도분 원가 × 100 (%p)")
                              BigDecimal contributionPp, Integer rank) {}
    record DaySales(List<SaleAudit> rows, RealizedTotals totals) {}

    static DaySales day(ReportDay day) {
        if (day == null) return new DaySales(List.of(), totals(List.of(), Set.of(Problem.HISTORY_MISSING)));
        var bySymbol = day.trades().stream().collect(Collectors.groupingBy(Trade::symbol));
        var mismatches = new HashSet<String>();
        day.fillsBySymbol().forEach((symbol, orders) -> {
            var rows = bySymbol.getOrDefault(symbol, List.of());
            if (!orders.agreesWith(KisPeriodProfit.fromTrades(rows).totals())) mismatches.add(symbol);
        });
        // If receipts are available for the day, missing one side of the comparison is also a discrepancy.
        if (!day.fillsBySymbol().isEmpty()) {
            for (var row : day.trades()) {
                if ((row.sellQuantity() > 0 || row.buyQuantity() > 0) && !day.fillsBySymbol().containsKey(row.symbol()))
                    mismatches.add(row.symbol());
            }
        }
        var sales = day.trades().stream().filter(row -> row.sellQuantity() > 0)
                .map(row -> check(row, mismatches.contains(row.symbol()))).toList();
        return new DaySales(sales, totals(sales, mismatches.isEmpty() ? Set.of() : Set.of(Problem.ORDER_MISMATCH)));
    }

    private static SaleAudit check(Trade row, boolean mismatch) {
        var issues = EnumSet.noneOf(Problem.class);
        if (mismatch) issues.add(Problem.ORDER_MISMATCH);
        if (row.loanDate() != null || !"현금".equals(row.tradeType())) issues.add(Problem.NON_CASH_TRADE);
        if (row.realizedProfitKrw() == null) issues.add(Problem.PROFIT_MISSING);
        if (row.feeKrw() == null || row.taxKrw() == null) issues.add(Problem.COSTS_MISSING);
        var price = row.purchasePriceKrw();
        var basis = price == null || price.signum() <= 0 ? null : price.multiply(valueOf(row.sellQuantity()));
        if (basis == null) issues.add(Problem.BASIS_MISSING);

        CostCheck check = null;
        BigDecimal net = null;
        if (issues.isEmpty()) {
            var gross = valueOf(row.sellAmountKrw()).subtract(basis);
            var costs = valueOf(row.feeKrw()).add(valueOf(row.taxKrw()));
            var reported = valueOf(row.realizedProfitKrw());
            // The broker can combine purchases and sales in a single row. No side-specific cost allocation then.
            if (row.buyQuantity() > 0 && costs.signum() != 0) {
                issues.add(Problem.MIXED_SIDE_COSTS);
            } else if (reported.compareTo(gross.subtract(costs)) == 0) {
                net = reported;
                check = costs.signum() == 0 ? CostCheck.ZERO_COST : CostCheck.REPORTED_NET;
            } else if (reported.compareTo(gross) == 0) {
                net = gross.subtract(costs);
                check = CostCheck.REPORTED_GROSS;
            } else {
                issues.add(Problem.PROFIT_MISMATCH);
            }
        }
        return new SaleAudit(row.tradingDay(), row.symbol(), row.name(), row.tradeType(), row.loanDate(),
                row.sellQuantity(), row.sellAmountKrw(), price, basis, row.realizedProfitKrw(),
                row.feeKrw(), row.taxKrw(), check, net, issues);
    }

    static RealizedTotals period(List<SaleAudit> sales, List<RealizedTotals> days) {
        var issues = EnumSet.noneOf(Problem.class);
        for (var day : days) issues.addAll(day.issues());
        issues.remove(Problem.NO_SALES);
        return totals(sales, issues);
    }

    private static RealizedTotals totals(List<SaleAudit> sales, Set<Problem> gaps) {
        var issues = EnumSet.noneOf(Problem.class);
        issues.addAll(gaps);
        for (var row : sales) issues.addAll(row.issues());
        if (!issues.isEmpty()) return new RealizedTotals(sales.size(), null, null, null, issues);
        if (sales.isEmpty()) return new RealizedTotals(0, ZERO, ZERO, null, Set.of(Problem.NO_SALES));
        var basis = sales.stream().map(SaleAudit::costBasisKrw).reduce(ZERO, BigDecimal::add);
        var net = sales.stream().map(SaleAudit::netProfitKrw).reduce(ZERO, BigDecimal::add);
        return new RealizedTotals(sales.size(), basis, net, percent(net, basis), issues);
    }

    static List<SymbolContribution> contributions(List<SaleAudit> sales, RealizedTotals period) {
        var groups = sales.stream().collect(Collectors.groupingBy(SaleAudit::symbol));
        Set<Problem> gaps = period.issues().contains(Problem.HISTORY_MISSING)
                ? Set.of(Problem.HISTORY_MISSING) : Set.of();
        var sorted = groups.values().stream().map(rows -> {
            var name = rows.stream().map(SaleAudit::name).filter(Objects::nonNull).findFirst().orElse(null);
            return new SymbolContribution(rows.getFirst().symbol(), name, totals(rows, gaps), null, null);
        }).sorted(Comparator.comparing((SymbolContribution s) -> s.realized().netProfitKrw(),
                Comparator.nullsLast(Comparator.reverseOrder())).thenComparing(SymbolContribution::symbol)).toList();
        // Incomplete periods expose known evidence only. Don't rank a subset as if it were the whole period.
        if (period.returnPct() == null) return sorted;
        var result = new ArrayList<SymbolContribution>();
        BigDecimal previous = null;
        int rank = 0;
        for (var item : sorted) {
            var net = item.realized().netProfitKrw();
            if (previous == null || net.compareTo(previous) != 0) rank = result.size() + 1;
            result.add(new SymbolContribution(item.symbol(), item.name(), item.realized(),
                    percent(net, period.costBasisKrw()), rank));
            previous = net;
        }
        return List.copyOf(result);
    }

    static BigDecimal percent(BigDecimal amount, BigDecimal basis) {
        return amount.movePointRight(2).divide(basis, 6, RoundingMode.HALF_UP);
    }
}
