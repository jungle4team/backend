package com.stock.api.kis;

import static com.stock.api.kis.KisGateway.invalid;
import static com.stock.api.kis.KisGateway.required;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** TTTC8715R reports aggregates. Each row can include both purchases and sales, with no order ID. */
public record KisTradeProfit(LocalDate day, String symbol, List<Row> rows, Totals totals) {
    public KisTradeProfit { rows = List.copyOf(rows); }

    public KisTradeProfit(LocalDate day, String symbol, List<Row> rows) { this(day, symbol, rows, null); }

    public record SideCosts(Long feeKrw, Long taxKrw, Long cashAmountKrw) {}
    public record Totals(SideCosts buy, SideCosts sell, Long realizedProfitKrw) {}

    public record Row(String tradeType, long buyQuantity, long buyAmountKrw,
                      long sellQuantity, long sellAmountKrw, Long feeKrw, Long taxKrw, boolean loan,
                      Long realizedProfitKrw, Long holdingQuantity) {
        public Row(String tradeType, long buyQuantity, long buyAmountKrw, long sellQuantity, long sellAmountKrw,
                   Long feeKrw, Long taxKrw, boolean loan) {
            this(tradeType, buyQuantity, buyAmountKrw, sellQuantity, sellAmountKrw, feeKrw, taxKrw, loan, null, null);
        }
    }

    static Row parse(JsonNode row, LocalDate day, String symbol) {
        if (!day.format(DateTimeFormatter.BASIC_ISO_DATE).equals(required(row, "trad_dt"))
                || !symbol.equals(required(row, "pdno")) || !row.path("trad_dvsn_name").isString()) throw invalid();
        String tradeType = required(row, "trad_dvsn_name");
        long bought = amount(row, "buy_qty");
        long paid = amount(row, "buy_amt");
        long sold = amount(row, "sll_qty");
        long received = amount(row, "sll_amt");
        if ((bought == 0) != (paid == 0) || (sold == 0) != (received == 0)) throw invalid();
        String loanDate = missing(row, "loan_dt") ? "" : required(row, "loan_dt");
        Long interest = optional(row, "loan_int");
        boolean loan = (!loanDate.isEmpty() && !"00000000".equals(loanDate)) || (interest != null && interest > 0);
        return new Row(tradeType, bought, paid, sold, received, optional(row, "fee"), optional(row, "tl_tax"), loan,
                signed(row, "rlzt_pfls"), optional(row, "hldg_qty"));
    }

    // Only a single page with a single result row can establish the scope of the aggregate.
    static Totals totals(JsonNode summary, Row row) {
        if (summary.isMissingNode() || summary.isNull()) return null;
        if (summary.isArray() && summary.size() == 1) summary = summary.path(0);
        if (!summary.isObject()) throw invalid();
        Long bought = optional(summary, "buyqty_smtl");
        Long paid = optional(summary, "buy_tr_amt_smtl");
        Long sold = optional(summary, "sll_qty_smtl");
        Long received = optional(summary, "sll_tr_amt_smtl");
        check(bought, row.buyQuantity());
        check(paid, row.buyAmountKrw());
        check(sold, row.sellQuantity());
        check(received, row.sellAmountKrw());
        Long fee = optional(summary, "tot_fee");
        Long tax = optional(summary, "tot_tltx");
        Long realized = signed(summary, "tot_rlzt_pfls");
        check(fee, row.feeKrw());
        check(tax, row.taxKrw());
        check(realized, row.realizedProfitKrw());
        if (bought == null || paid == null || sold == null || received == null) return null;
        var buy = new SideCosts(optional(summary, "buy_fee_smtl"), optional(summary, "buy_tax_smtl"),
                optional(summary, "buy_excc_amt_smtl"));
        var sell = new SideCosts(optional(summary, "sll_fee_smtl"), optional(summary, "sll_tltx_smtl"),
                optional(summary, "sll_excc_amt_smtl"));
        checkSum(buy.feeKrw(), sell.feeKrw(), fee != null ? fee : row.feeKrw());
        checkSum(buy.taxKrw(), sell.taxKrw(), tax != null ? tax : row.taxKrw());
        return new Totals(buy, sell, realized);
    }

    private static void check(Long actual, Long expected) {
        if (actual != null && expected != null && !actual.equals(expected)) throw invalid();
    }

    private static void checkSum(Long buy, Long sell, Long total) {
        if (total != null && ((buy != null && buy > total) || (sell != null && sell > total))) throw invalid();
        if (buy == null || sell == null) return;
        try {
            check(Math.addExact(buy, sell), total);
        } catch (ArithmeticException overflow) {
            throw invalid();
        }
    }

    private static boolean missing(JsonNode row, String field) {
        var value = row.path(field);
        return value.isMissingNode() || value.isNull() || value.isString() && value.asString().isBlank();
    }

    private static Long optional(JsonNode row, String field) {
        return missing(row, field) ? null : amount(row, field);
    }

    private static Long signed(JsonNode row, String field) {
        return missing(row, field) ? null : integer(row, field, true);
    }

    private static long amount(JsonNode row, String field) {
        return integer(row, field, false);
    }

    private static long integer(JsonNode row, String field, boolean signed) {
        // JSON floating-point values may already have lost digits during tree decoding.
        if (!row.path(field).isString() && !row.path(field).isIntegralNumber()) throw invalid();
        String value = required(row, field);
        if (!value.matches((signed ? "[+-]?" : "") + "[0-9]{1,30}([.]0{1,10})?")) throw invalid();
        try {
            return new BigDecimal(value).longValueExact();
        } catch (ArithmeticException e) {
            throw invalid();
        }
    }
}
