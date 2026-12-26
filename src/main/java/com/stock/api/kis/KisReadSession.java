package com.stock.api.kis;

import static com.stock.api.kis.KisGateway.*;

import com.stock.api.kis.KisBalanceClient.Balance;
import com.stock.api.kis.KisBalanceClient.Holding;
import com.stock.api.kis.KisReadRequest.BuyingPower;
import com.stock.api.kis.KisReadRequest.Market;
import com.stock.api.kis.KisReadRequest.Price;
import com.stock.api.kis.KisReadRequest.Quote;
import com.stock.api.kis.KisReadRequest.SellingPower;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** 한 번의 인증된 조회에만 사용한다. 페이지 상태는 재시도 때 처음부터 다시 만든다. */
final class KisReadSession {
    private record Cursor(String fk, String nk) {}
    private final KisGateway gateway;
    private final KisCredentials input;
    private final Token token;

    KisReadSession(KisGateway gateway, KisCredentials input, Token token) {
        this.gateway = gateway;
        this.input = input;
        this.token = token;
    }

    Price currentPrice(Market market, String symbol) {
        var output = gateway.currentPrice(input, token, market, symbol).body().path("output");
        return new Price(market, symbol, decimal(output, "stck_prpr"));
    }

    Quote detailedQuote(Market market, String symbol) {
        var row = singleOutput(gateway.currentPrice(input, token, market, symbol));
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
        var output = singleOutput(gateway.buyableAmount(input, token, symbol, limitPriceKrw));
        BigDecimal amount = decimal(output, "nrcvb_buy_amt");
        if (amount.signum() < 0) throw invalid();
        return new BuyingPower(symbol, amount, availableQuantity(output, "nrcvb_buy_qty"));
    }

    SellingPower sellableQuantity(String symbol) {
        var output = singleOutput(gateway.sellableQuantity(input, token, symbol));
        if (!symbol.equals(required(output, "pdno"))) throw invalid();
        return new SellingPower(symbol, availableQuantity(output, "ord_psbl_qty"));
    }

    // 단일 종목 결과만 허용한다. 불완전한 응답을 주문 가능량 0으로 해석하지 않는다.
    private JsonNode singleOutput(Page page) {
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
        BigDecimal deposit = null;
        BigDecimal d2EstimatedDeposit = null;
        Cursor cursor = new Cursor("", "");
        for (int page = 0; page < 100; page++) {
            Page result = gateway.balance(input, token, cursor.fk(), cursor.nk(), page > 0);
            JsonNode body = result.body();
            if (page == 0) {
                var summary = body.path("output2");
                if (!summary.isArray() || summary.size() != 1) throw invalid();
                deposit = decimal(summary.path(0), "dnca_tot_amt");
                d2EstimatedDeposit = decimal(summary.path(0), "prvs_rcdl_excc_amt");
            }
            var rows = body.path("output1");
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
                var holding = new Holding(symbol, required(row, "prdt_name"), quantity,
                        decimal(row, "pchs_avg_pric"), decimal(row, "prpr"), decimal(row, "fltt_rt"),
                        decimal(row, "evlu_pfls_amt"), decimal(row, "evlu_pfls_rt"));
                if (positions.putIfAbsent(symbol, holding) != null) throw invalid();
            }
            switch (result.continuation()) {
                case "", "D", "E" -> {
                    return new Balance(Instant.now(), deposit, d2EstimatedDeposit, List.copyOf(positions.values()));
                }
                case "M", "F" -> {
                    // 공백으로 채운 연속조회 키는 한투가 보낸 그대로 전달한다.
                    var fk = body.path("ctx_area_fk100");
                    var nk = body.path("ctx_area_nk100");
                    if (!fk.isString() || !nk.isString() || nk.asString().isBlank()) throw invalid();
                    cursor = new Cursor(fk.asString(), nk.asString());
                    if (!cursors.add(cursor)) throw invalid();
                }
                default -> throw invalid();
            }
        }
        throw invalid();
    }

    private BigDecimal decimal(JsonNode row, String field) {
        try {
            return new BigDecimal(required(row, field));
        } catch (NumberFormatException e) {
            throw invalid();
        }
    }
}
