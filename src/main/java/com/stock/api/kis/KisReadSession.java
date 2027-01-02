package com.stock.api.kis;

import static com.stock.api.kis.KisGateway.*;

import com.stock.api.order.execution.VerifiedCancellations;
import org.springframework.jdbc.core.JdbcTemplate;
import com.stock.api.kis.KisBalanceClient.Balance;
import com.stock.api.kis.KisBalanceClient.Holding;
import com.stock.api.kis.KisReadRequest.BuyingPower;
import com.stock.api.kis.KisReadRequest.Market;
import com.stock.api.kis.KisReadRequest.Price;
import com.stock.api.kis.KisReadRequest.Quote;
import com.stock.api.kis.KisReadRequest.SellingPower;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** 한 번의 인증된 조회에만 사용한다. 페이지 상태는 재시도 때 처음부터 다시 만든다. */
final class KisReadSession {
    private record Cursor(String fk, String nk) {}
    private final KisGateway gateway;
    private final KisCredentials input;
    private final Token token;
    private final JdbcTemplate db;
    private final long accountId;

    KisReadSession(KisGateway gateway, KisCredentials input, Token token) {
        this(gateway, input, token, null, 0);
    }

    KisReadSession(KisGateway gateway, KisCredentials input, Token token, JdbcTemplate db, long accountId) {
        this.db = db;
        this.accountId = accountId;
        this.gateway = gateway;
        this.input = input;
        this.token = token;
    }

    LocalDate settlementDay(LocalDate day) {
        return gateway.settlementDay(input, token, day);
    }

    static Price currentPrice(Page page, Market market, String symbol) {
        var output = page.body().path("output");
        if (!symbol.equals(required(output, "stck_shrn_iscd"))) throw invalid();
        return new Price(market, symbol, decimal(output, "stck_prpr"));
    }

    static Quote detailedQuote(Page page, Market market, String symbol) {
        var row = singleOutput(page);
        if (row.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (!symbol.equals(required(row, "stck_shrn_iscd"))) throw invalid();
        long price = quoteNumber(row, "stck_prpr");
        if (price == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return new Quote(market, symbol, quoteDate(row, "stck_bsop_date"), price,
                quoteNumber(row, "stck_oprc"), quoteNumber(row, "stck_hgpr"),
                quoteNumber(row, "stck_lwpr"), quoteNumber(row, "acml_vol"),
                week52Price(row, "w52_hgpr"), quoteDate(row, "w52_hgpr_date"),
                quotePercent(row, "w52_hgpr_vrss_prpr_ctrt"),
                week52Price(row, "w52_lwpr"), quoteDate(row, "w52_lwpr_date"),
                quotePercent(row, "w52_lwpr_vrss_prpr_ctrt"));
    }

    private static long quoteNumber(JsonNode row, String field) {
        String value = required(row, field);
        if (!value.matches("[0-9]+")) throw invalid();
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw invalid();
        }
    }

    private static boolean missing(JsonNode row, String field) {
        var value = row.path(field);
        return value.isMissingNode() || value.isNull() || value.isString() && value.asString().isBlank();
    }

    private static Long week52Price(JsonNode row, String field) {
        if (missing(row, field)) return null;
        long value = quoteNumber(row, field);
        return value == 0 ? null : value;
    }

    private static LocalDate quoteDate(JsonNode row, String field) {
        if (missing(row, field)) return null;
        String value = required(row, field);
        if ("00000000".equals(value)) return null;
        if (!value.matches("[0-9]{8}")) throw invalid();
        try {
            return LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeParseException e) {
            throw invalid();
        }
    }

    private static BigDecimal quotePercent(JsonNode row, String field) {
        if (missing(row, field)) return null;
        String value = required(row, field);
        if (!value.matches("[+-]?[0-9]+([.][0-9]+)?")) throw invalid();
        return new BigDecimal(value);
    }

    BuyingPower buyableAmount(String symbol, Long limitPriceKrw) {
        var market = singleOutput(gateway.buyableAmount(input, token, symbol, null));
        var amount = buyableCash(market);
        long quantity = availableQuantity(market, "nrcvb_buy_qty");
        KisReadRequest.LimitReference reference = null;
        if (limitPriceKrw != null) {
            var limit = singleOutput(gateway.buyableAmount(input, token, symbol, limitPriceKrw));
            reference = new KisReadRequest.LimitReference(limitPriceKrw, buyableCash(limit),
                    availableQuantity(limit, "nrcvb_buy_qty"));
        }
        return new BuyingPower(symbol, amount, quantity, reference);
    }

    KisReadRequest.CashQuote cashQuote(String symbol, Long limit) {
        var row = singleOutput(gateway.buyableAmount(input, token, symbol, limit));
        return new KisReadRequest.CashQuote(buyableCash(row), availableQuantity(row, "nrcvb_buy_qty"),
                decimal(row, "ord_psbl_cash"), availableQuantity(row, "psbl_qty_calc_unpr"));
    }

    private BigDecimal buyableCash(JsonNode output) {
        BigDecimal amount = decimal(output, "nrcvb_buy_amt");
        if (amount.signum() < 0) throw invalid();
        return amount;
    }

    SellingPower sellableQuantity(String symbol) {
        var output = singleOutput(gateway.sellableQuantity(input, token, symbol));
        if (!symbol.equals(required(output, "pdno"))) throw invalid();
        return new SellingPower(symbol, availableQuantity(output, "ord_psbl_qty"));
    }

    // 단일 종목 결과만 허용한다. 불완전한 응답을 주문 가능량 0으로 해석하지 않는다.
    private static JsonNode singleOutput(Page page) {
        switch (page.continuation()) {
            case "", "D", "E" -> {}
            default -> throw invalid();
        }
        var output = page.body().path("output");
        if (output.isArray() && output.size() == 1) output = output.path(0);
        if (!output.isObject()) throw invalid();
        return output;
    }

    private long availableQuantity(JsonNode row, String field) {
        try {
            long quantity = decimal(row, field).longValueExact();
            if (quantity < 0) throw invalid();
            return quantity;
        } catch (ArithmeticException e) {
            throw invalid();
        }
    }

    Balance balance() {
        var cursors = new HashSet<Cursor>();
        var positions = new LinkedHashMap<String, Holding>();
        Page result = gateway.balance(input, token, "", "", false);
        var summary = result.body().path("output2");
        if (!summary.isArray() || summary.size() != 1) throw invalid();
        var first = summary.path(0);
        var deposit = decimal(first, "dnca_tot_amt");
        var d2EstimatedDeposit = decimal(first, "prvs_rcdl_excc_amt");
        var totalAssets = decimal(first, "tot_evlu_amt");
        var netAssets = missing(first, "nass_amt") ? null : decimal(first, "nass_amt");
        var totalPurchaseAmount = decimal(first, "pchs_amt_smtl_amt");
        var holdingsValue = decimal(first, "evlu_amt_smtl_amt");
        var evaluationPnl = decimal(first, "evlu_pfls_smtl_amt");
        for (int page = 1; ; page++) {
            var rows = result.body().path("output1");
            if (!rows.isArray()) throw invalid();
            for (var row : rows) {
                long quantity;
                try {
                    quantity = decimal(row, "hldg_qty").longValueExact();
                } catch (ArithmeticException e) {
                    throw invalid();
                }
                if (quantity <= 0) continue;
                String symbol = required(row, "pdno");
                var amount = decimal(row, "evlu_amt");
                var weight = totalAssets.signum() <= 0 ? null
                        : amount.movePointRight(2).divide(totalAssets, 2, RoundingMode.HALF_UP);
                var holding = new Holding(symbol, required(row, "prdt_name"), quantity,
                        decimal(row, "pchs_avg_pric"), decimal(row, "pchs_amt"),
                        decimal(row, "prpr"), decimal(row, "fltt_rt"),
                        decimal(row, "evlu_pfls_amt"), decimal(row, "evlu_pfls_rt"), amount, weight);
                if (positions.putIfAbsent(symbol, holding) != null) throw invalid();
            }
            var cursor = nextCursor(result, cursors);
            if (cursor == null) {
                return new Balance(Instant.now(), deposit, d2EstimatedDeposit, totalAssets, netAssets,
                        totalPurchaseAmount, holdingsValue, evaluationPnl, List.copyOf(positions.values()));
            }
            if (page == 100) throw invalid();
            result = gateway.balance(input, token, cursor.fk(), cursor.nk(), true);
        }
    }

    private Cursor nextCursor(Page result, Set<Cursor> seen) {
        return switch (result.continuation()) {
            case "", "D", "E" -> null;
            case "M", "F" -> {
                // 한투의 공백 패딩까지 보존한다.
                var fk = result.body().path("ctx_area_fk100");
                var nk = result.body().path("ctx_area_nk100");
                if (!fk.isString() || !nk.isString() || nk.asString().isBlank()) throw invalid();
                var cursor = new Cursor(fk.asString(), nk.asString());
                if (!seen.add(cursor)) throw invalid();
                yield cursor;
            }
            default -> throw invalid();
        };
    }

    Page executionPage(LocalDate day, String fk, String nk, boolean next) {
        return gateway.dailyOrders(input, token, day, fk, nk, next);
    }

    @FunctionalInterface
    private interface PageReader {
        Page read(String fk, String nk, boolean next);
    }

    // The two order TRs have independent cursors. Never return a partially read period.
    private JsonNode readPeriod(PageReader reader, Consumer<JsonNode> accept) {
        var cursors = new HashSet<Cursor>();
        Cursor cursor = new Cursor("", "");
        for (int page = 0; page < 100; page++) {
            Page result = reader.read(cursor.fk(), cursor.nk(), page > 0);
            var rows = result.body().path("output1");
            if (!rows.isArray() || (page > 0 && rows.isEmpty())) throw invalid();
            rows.forEach(accept);
            cursor = nextCursor(result, cursors);
            // A page total has no guaranteed scope across multiple pages.
            if (cursor == null) return page == 0 ? result.body().path("output2") : null;
            if (rows.isEmpty() || cursor.fk().length() > 100 || cursor.nk().length() > 100) throw invalid();
        }
        throw invalid();
    }

    List<KisOrderHistory.Entry> periodOrders(KisReadRequest.TradingPeriod period) {
        var orders = new ArrayList<KisOrderHistory.Entry>();
        if (!period.to.isBefore(period.recentFrom)) {
            LocalDate start = period.from.isBefore(period.recentFrom) ? period.recentFrom : period.from;
            orderRange(period, start, period.to, false, orders);
        }
        if (period.from.isBefore(period.recentFrom)) {
            LocalDate end = period.to.isBefore(period.recentFrom) ? period.to : period.recentFrom.minusDays(1);
            orderRange(period, period.from, end, true, orders);
        }
        orders.sort(Comparator.comparing(KisOrderHistory.Entry::orderedAt).reversed()
                .thenComparing(KisOrderHistory.Entry::orderNo));
        return List.copyOf(orders);
    }

    private void orderRange(KisReadRequest.TradingPeriod period, LocalDate from, LocalDate to,
                            boolean archived, List<KisOrderHistory.Entry> orders) {
        var daily = new LinkedHashMap<LocalDate, List<JsonNode>>();
        readPeriod((fk, nk, next) -> gateway.periodOrders(input, token, from, to, period.symbol,
                archived, fk, nk, next), row -> {
            var day = periodDay(row, "ord_dt", from, to, period.symbol);
            daily.computeIfAbsent(day, ignored -> new ArrayList<>()).add(row);
        });
        // 원주문과 취소가 다른 페이지에 올 수 있다. 주문번호는 날짜와 지점별로 구분한다.
        record Receipt(String branch, String number) {}
        daily.forEach((day, rows) -> {
            var cancellations = VerifiedCancellations.resolve(db, accountId, day, rows);
            var seen = new HashSet<Receipt>();
            for (var row : rows) {
                var order = KisOrderHistory.parse(row, day, cancellations);
                if (!seen.add(new Receipt(order.branch(), order.orderNo()))) throw invalid();
                orders.add(order);
            }
        });
    }

    KisPeriodProfit periodProfits(KisReadRequest.TradingPeriod period) {
        var trades = new ArrayList<KisPeriodProfit.Trade>();
        var summary = readPeriod((fk, nk, next) -> gateway.tradeProfit(input, token, period.from, period.to,
                period.symbol, fk, nk, next), row -> {
            var day = periodDay(row, "trad_dt", period.from, period.to, period.symbol);
            trades.add(KisPeriodProfit.parse(row, day));
        });
        return KisPeriodProfit.summarize(trades, summary);
    }

    private static LocalDate periodDay(JsonNode row, String field, LocalDate from, LocalDate to, String symbol) {
        var day = quoteDate(row, field);
        var code = required(row, "pdno");
        if (day == null || day.isBefore(from) || day.isAfter(to) || !code.matches("[0-9A-Z]{6}")
                || (!symbol.isEmpty() && !symbol.equals(code))) throw invalid();
        return day;
    }

    KisTradeProfit tradeProfit(LocalDate date, String symbol) {
        var trades = new ArrayList<KisTradeProfit.Row>();
        var summary = readPeriod((fk, nk, next) -> gateway.tradeProfit(input, token, date, symbol, fk, nk, next),
                row -> trades.add(KisTradeProfit.parse(row, date, symbol)));
        var totals = summary != null && trades.size() == 1
                ? KisTradeProfit.totals(summary, trades.getFirst()) : null;
        return new KisTradeProfit(date, symbol, trades, totals);
    }

    KisOrderHistory dailyOrders(LocalDate date) {
        var cursors = new HashSet<Cursor>();
        var daily = new ArrayList<JsonNode>();
        Cursor cursor = new Cursor("", "");
        for (int page = 0; page < 100; page++) {
            var result = gateway.dailyOrders(input, token, date, cursor.fk(), cursor.nk(), page > 0);
            var rows = result.body().path("output1");
            if (!rows.isArray()) throw invalid();
            rows.forEach(daily::add);
            cursor = nextCursor(result, cursors);
            if (cursor != null) continue;
            var cancellations = VerifiedCancellations.resolve(db, accountId, date, daily);
            var orders = new ArrayList<KisOrderHistory.Entry>();
            var seen = new HashSet<String>();
            for (var row : daily) {
                var order = KisOrderHistory.parse(row, date, cancellations);
                if (!seen.add(order.orderNo())) throw invalid();
                orders.add(order);
            }
            return new KisOrderHistory(date, Instant.now(), List.copyOf(orders));
        }
        throw invalid();
    }
}
