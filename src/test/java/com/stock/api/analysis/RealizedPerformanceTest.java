package com.stock.api.analysis;

import com.stock.api.analysis.RealizedPerformance.*;
import com.stock.api.kis.KisPeriodProfit.Trade;
import com.stock.api.order.TradingHistoryStore.OrderFills;
import com.stock.api.order.TradingHistoryStore.ReportDay;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

class RealizedPerformanceTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 29);

    private Trade sale(String symbol, String price, long proceeds, Long reported, Long fee, Long tax) {
        return new Trade(DAY, symbol, null, "현금", null, price == null ? null : new BigDecimal(price),
                0, 0, null, 2, proceeds, reported, null, fee, tax);
    }

    private DaySales read(Trade... rows) {
        return RealizedPerformance.day(new ReportDay(Instant.EPOCH, List.of(rows), Map.of()));
    }

    @Test void preservesDecimalBasisAndDoesNotSubtractCostsFromANetLossAgain() {
        var day = read(sale("005930", "70.50", 134, -10L, 2L, 1L));
        assertEquals(CostCheck.REPORTED_NET, day.rows().getFirst().costCheck());
        assertEquals(0, valueOf(141).compareTo(day.totals().costBasisKrw()));
        assertEquals(0, valueOf(-10).compareTo(day.totals().netProfitKrw()));
        assertEquals(new BigDecimal("-7.092199"), day.totals().returnPct());
    }

    @Test void contributionsSumToReturnEvenWhenWinnersAndLosersCancelAndRanksTie() {
        var day = read(sale("000660", "50", 110, 10L, 0L, 0L),
                sale("000100", "50", 110, 10L, 0L, 0L),
                sale("005930", "100", 180, -20L, 0L, 0L));
        var rows = RealizedPerformance.contributions(day.rows(), day.totals());
        assertEquals(List.of("000100", "000660", "005930"), rows.stream().map(SymbolContribution::symbol).toList());
        assertEquals(List.of(1, 1, 3), rows.stream().map(SymbolContribution::rank).toList());
        assertEquals(new BigDecimal("2.500000"), rows.getFirst().contributionPp());
        assertEquals(new BigDecimal("-5.000000"), rows.getLast().contributionPp());
        assertEquals(day.totals().returnPct(), rows.stream().map(SymbolContribution::contributionPp)
                .reduce(ZERO, BigDecimal::add));
    }

    @Test void missingOrInconsistentEvidenceCannotProduceAnInventedNetReturn() {
        var day = read(sale("000001", null, 120, 20L, 0L, 0L),
                sale("000002", "0", 120, 20L, 0L, 0L),
                sale("000003", "50", 120, null, 0L, 0L),
                sale("000004", "50", 120, 20L, 0L, null),
                sale("000005", "50", 120, 18L, 1L, 0L));
        assertNull(day.totals().returnPct());
        assertNull(day.totals().netProfitKrw());
        assertTrue(day.rows().stream().allMatch(row -> row.netProfitKrw() == null));
        assertEquals(List.of(Problem.BASIS_MISSING, Problem.BASIS_MISSING, Problem.PROFIT_MISSING,
                        Problem.COSTS_MISSING, Problem.PROFIT_MISMATCH),
                day.rows().stream().map(row -> row.issues().iterator().next()).toList());
    }

    @Test void buyAmountsNeverBecomeSaleCostsAndMixedFeesAreNotAssignedToASale() {
        var buy = new Trade(DAY, "000660", null, "현금", null, ONE, 1000, 1000, null, 0, 0, null, null, 20L, 0L);
        var result = read(buy, sale("005930", "50", 130, 30L, 1L, 2L));
        assertEquals(valueOf(100), result.totals().costBasisKrw());
        assertEquals(valueOf(27), result.totals().netProfitKrw());
        assertEquals(new BigDecimal("27.000000"), result.totals().returnPct());
        var mixed = new Trade(DAY, "000660", null, "현금", null, ONE, 1000, 1000, null, 10, 30, 20L, null, 1L, 0L);
        assertTrue(read(mixed).totals().issues().contains(Problem.MIXED_SIDE_COSTS));
        var loan = new Trade(DAY, "000660", null, "신용", DAY.minusMonths(1), ONE, 0, 0, null, 10, 30, 20L, null, 1L, 0L);
        assertTrue(read(loan).totals().issues().contains(Problem.NON_CASH_TRADE));
    }

    @Test void checksOrderAmountsBySymbolEvenIfDailyTotalsMatch() {
        var rows = List.of(sale("005930", "50", 130, 30L, 1L, 2L), sale("000660", "50", 120, 20L, 1L, 2L));
        var swapped = Map.of("005930", new OrderFills(0, ZERO, 2, valueOf(120)),
                "000660", new OrderFills(0, ZERO, 2, valueOf(130)));
        var result = RealizedPerformance.day(new ReportDay(Instant.EPOCH, rows, swapped));
        assertTrue(result.totals().issues().contains(Problem.ORDER_MISMATCH));
        assertNull(result.totals().returnPct());
        var missing = RealizedPerformance.day(new ReportDay(Instant.EPOCH, List.of(), swapped));
        assertTrue(missing.totals().issues().contains(Problem.ORDER_MISMATCH));
        assertNull(missing.totals().netProfitKrw());
        var partial = RealizedPerformance.day(new ReportDay(Instant.EPOCH, rows,
                Map.of("005930", new OrderFills(0, ZERO, 2, valueOf(130)))));
        assertTrue(partial.totals().issues().contains(Problem.ORDER_MISMATCH));
        assertNull(partial.totals().netProfitKrw());
    }
}
