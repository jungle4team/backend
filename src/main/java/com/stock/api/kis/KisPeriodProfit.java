package com.stock.api.kis;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

import static com.stock.api.kis.KisGateway.invalid;
import static com.stock.api.kis.KisGateway.required;
import static com.stock.api.kis.KisTradeProfit.optional;
import static com.stock.api.kis.KisTradeProfit.signed;

/** TTTC8715R gives trade-date aggregates, not executions or per-order P&L. */
public record KisPeriodProfit(List<Trade> trades, List<DailyProfit> daily, List<SymbolProfit> bySymbol,
                              ProfitTotals totals) {
    public KisPeriodProfit {
        trades = List.copyOf(trades);
        daily = List.copyOf(daily);
        bySymbol = List.copyOf(bySymbol);
    }

    @Schema(name = "PeriodTrade")
    public record Trade(LocalDate tradingDay, String symbol, String name, String tradeType, LocalDate loanDate,
                        BigDecimal purchasePriceKrw, long buyQuantity, long buyAmountKrw,
                        BigDecimal sellPriceKrw, long sellQuantity, long sellAmountKrw,
                        @Schema(description = "증권사 실현손익(원). 미제공 시 null. 비용을 다시 차감하지 않음")
                        Long realizedProfitKrw, BigDecimal profitRatePct, Long feeKrw, Long taxKrw) {}

    public record ProfitTotals(long buyQuantity, long buyAmountKrw, long sellQuantity, long sellAmountKrw,
                               @Schema(description = "매도 손익 확인 불가 시 null. 매수 대금은 손익에 포함하지 않음")
                               Long realizedProfitKrw, Long feeKrw, Long taxKrw) {}

    public record DailyProfit(LocalDate tradingDay, ProfitTotals totals) {}
    public record SymbolProfit(String symbol, String name, ProfitTotals totals) {}

    static Trade parse(JsonNode row, LocalDate day) {
        String symbol = required(row, "pdno");
        var values = KisTradeProfit.parse(row, day, symbol);
        var name = row.path("prdt_name").asString("").strip();
        LocalDate loan = null;
        if (row.hasNonNull("loan_dt")) {
            var value = row.path("loan_dt").asString("").strip();
            if (!value.isEmpty() && !"00000000".equals(value)) {
                try {
                    loan = LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE);
                } catch (DateTimeParseException e) {
                    throw invalid();
                }
            }
        }
        return new Trade(day, symbol, name.isEmpty() ? null : name, values.tradeType(), loan,
                optionalDecimal(row, "pchs_unpr", false), values.buyQuantity(), values.buyAmountKrw(),
                optionalDecimal(row, "sll_pric", false), values.sellQuantity(), values.sellAmountKrw(),
                values.realizedProfitKrw(), optionalDecimal(row, "pfls_rt", true), values.feeKrw(), values.taxKrw());
    }

    private static BigDecimal optionalDecimal(JsonNode row, String field, boolean allowNegative) {
        var value = row.path(field);
        if (value.isMissingNode() || value.isNull() || value.isString() && value.asString().isBlank()) return null;
        var text = required(row, field);
        if (!text.matches("[+-]?[0-9]{1,30}([.][0-9]{1,18})?")) throw invalid();
        var number = new BigDecimal(text);
        if (!allowNegative && number.signum() < 0) throw invalid();
        return number;
    }

    /** Recompute from saved rows only. A broker summary for a different scope cannot be apportioned. */
    public static KisPeriodProfit fromTrades(List<Trade> trades) {
        return summarize(new ArrayList<>(trades), null);
    }

    static KisPeriodProfit summarize(List<Trade> trades, JsonNode summary) {
        record Key(LocalDate date, String symbol, String type, LocalDate loanDate) {}
        var seen = new HashSet<Key>();
        for (var trade : trades) {
            if (!seen.add(new Key(trade.tradingDay(), trade.symbol(), trade.tradeType(), trade.loanDate()))) {
                throw invalid();
            }
        }
        trades.sort(Comparator.comparing(Trade::tradingDay).reversed().thenComparing(Trade::symbol));
        var byDay = trades.stream().collect(Collectors.groupingBy(Trade::tradingDay,
                LinkedHashMap::new, Collectors.toList()));
        var days = byDay.entrySet().stream()
                .map(group -> new DailyProfit(group.getKey(), sum(group.getValue()))).toList();
        var symbols = trades.stream().collect(Collectors.groupingBy(Trade::symbol, TreeMap::new, Collectors.toList()))
                .entrySet().stream().map(group -> new SymbolProfit(group.getKey(),
                        group.getValue().stream().map(Trade::name).filter(Objects::nonNull).findFirst().orElse(null),
                        sum(group.getValue()))).toList();
        var total = sum(trades);
        if (summary != null && !summary.isMissingNode() && !summary.isNull()) {
            if (summary.isArray()) {
                if (summary.size() > 1) throw invalid();
                summary = summary.path(0);
            }
            if (!summary.isMissingNode()) total = reconcile(total, summary);
        }
        return new KisPeriodProfit(trades, days, symbols, total);
    }

    private static ProfitTotals sum(List<Trade> trades) {
        long bought = 0, paid = 0, sold = 0, received = 0;
        Long profit = 0L, fees = 0L, taxes = 0L;
        try {
            for (var trade : trades) {
                bought = Math.addExact(bought, trade.buyQuantity());
                paid = Math.addExact(paid, trade.buyAmountKrw());
                sold = Math.addExact(sold, trade.sellQuantity());
                received = Math.addExact(received, trade.sellAmountKrw());
                // A buy-only row doesn't require a realized result. A missing sale result is unknown.
                if (trade.sellQuantity() > 0 || trade.realizedProfitKrw() != null) {
                    profit = add(profit, trade.realizedProfitKrw());
                }
                fees = add(fees, trade.feeKrw());
                taxes = add(taxes, trade.taxKrw());
            }
        } catch (ArithmeticException overflow) {
            throw invalid();
        }
        return new ProfitTotals(bought, paid, sold, received, profit, fees, taxes);
    }

    private static Long add(Long total, Long value) {
        if (total == null || value == null) return null;
        return Math.addExact(total, value);
    }

    // Never allocate a missing daily value out of a whole-period summary.
    private static ProfitTotals reconcile(ProfitTotals total, JsonNode summary) {
        if (!summary.isObject()) throw invalid();
        var bought = optional(summary, "buyqty_smtl");
        var paid = optional(summary, "buy_tr_amt_smtl");
        var sold = optional(summary, "sll_qty_smtl");
        var received = optional(summary, "sll_tr_amt_smtl");
        verify(total.buyQuantity(), bought);
        verify(total.buyAmountKrw(), paid);
        verify(total.sellQuantity(), sold);
        verify(total.sellAmountKrw(), received);
        var profit = signed(summary, "tot_rlzt_pfls");
        var fees = optional(summary, "tot_fee");
        var tax = optional(summary, "tot_tltx");
        verify(total.realizedProfitKrw(), profit);
        verify(total.feeKrw(), fees);
        verify(total.taxKrw(), tax);
        if (bought == null || paid == null || sold == null || received == null) return total;
        return new ProfitTotals(bought, paid, sold, received,
                profit == null ? total.realizedProfitKrw() : profit,
                fees == null ? total.feeKrw() : fees, tax == null ? total.taxKrw() : tax);
    }

    private static void verify(Long computed, Long reported) {
        if (computed != null && reported != null && !computed.equals(reported)) throw invalid();
    }
}
