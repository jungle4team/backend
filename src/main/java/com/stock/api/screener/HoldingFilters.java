package com.stock.api.screener;

import com.stock.api.analysis.AccountSnapshot.Quote;
import com.stock.api.market.model.StockSymbol;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;
import org.springframework.web.server.ResponseStatusException;

/** 필드별 단일 비교 또는 하한·상한을 조합한 구간. 조회 전에 요청 전체를 검증한다. */
record HoldingFilters(List<Filter> filters, String afterSymbol) {
    private static final Set<String> PARAMETERS = Set.of("marketCapKrw", "dayChangePct", "tradingValueKrw", "afterSymbol");

    static HoldingFilters parse(MultiValueMap<String, String> params) {
        if (!PARAMETERS.containsAll(params.keySet())) throw invalid();
        var filters = new ArrayList<Filter>();
        add(filters, "marketCapKrw", Quote::marketCapKrw, params.get("marketCapKrw"));
        add(filters, "dayChangePct", Quote::dayChangePct, params.get("dayChangePct"));
        add(filters, "tradingValueKrw", Quote::tradingValueKrw, params.get("tradingValueKrw"));
        if (filters.isEmpty()) throw invalid();
        String cursor = params.getFirst("afterSymbol");
        if (params.containsKey("afterSymbol") && (params.get("afterSymbol").size() != 1 || !StockSymbol.valid(cursor)))
            throw invalid();
        return new HoldingFilters(List.copyOf(filters), cursor);
    }

    boolean needsMarketQuotes() {
        return filters.stream().anyMatch(f -> !f.field().equals("dayChangePct"));
    }

    private static void add(List<Filter> filters, String field, Function<Quote, BigDecimal> read, List<String> inputs) {
        if (inputs == null) return;
        if (inputs.isEmpty() || inputs.size() > 2) throw invalid();
        String format = field.equals("dayChangePct") ? "-?[0-9]{1,5}(\\.[0-9]{1,2})?" : "[0-9]{1,19}";
        Bound lower = null, upper = null;
        for (String input : inputs) {
            if (input == null) throw invalid();
            String[] parts = input.split(":", 2);
            if (parts.length != 2 || !parts[1].matches(format)) throw invalid();
            var value = new BigDecimal(parts[1]);
            switch (parts[0]) {
                case "gt", "gte" -> {
                    if (lower != null) throw invalid();
                    lower = new Bound(value, parts[0].equals("gte"));
                }
                case "lt", "lte" -> {
                    if (upper != null) throw invalid();
                    upper = new Bound(value, parts[0].equals("lte"));
                }
                case "eq" -> {
                    if (inputs.size() != 1) throw invalid();
                    lower = upper = new Bound(value, true);
                }
                default -> throw invalid();
            }
        }
        if (lower != null && upper != null) {
            int order = lower.value().compareTo(upper.value());
            if (order > 0 || order == 0 && !(lower.inclusive() && upper.inclusive())) throw invalid();
        }
        filters.add(new Filter(field, read, lower, upper));
    }

    private record Bound(BigDecimal value, boolean inclusive) {
        boolean allows(int comparison) {
            return comparison > 0 || inclusive && comparison == 0;
        }
    }

    record Filter(String field, Function<Quote, BigDecimal> read, Bound lower, Bound upper) {
        boolean matches(BigDecimal value) {
            return (lower == null || lower.allows(value.compareTo(lower.value())))
                    && (upper == null || upper.allows(upper.value().compareTo(value)));
        }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
