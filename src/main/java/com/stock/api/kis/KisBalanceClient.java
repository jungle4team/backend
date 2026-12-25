package com.stock.api.kis;

import static com.stock.api.kis.KisGateway.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

@Service
public class KisBalanceClient {
    public record Holding(String symbol, String name, long quantity, BigDecimal averagePriceKrw,
                          BigDecimal currentPriceKrw, BigDecimal dayChangePct, BigDecimal evaluationPnlKrw,
                          BigDecimal returnPct) {}
    public record Balance(Instant fetchedAt, BigDecimal depositKrw, List<Holding> holdings) {}
    private record Cursor(String fk, String nk) {}
    private final KisGateway gateway;
    private final KisTokenProvider tokens;
    private final KisVault vault;

    public KisBalanceClient(KisGateway gateway, KisTokenProvider tokens, KisVault vault) {
        this.gateway = gateway;
        this.tokens = tokens;
        this.vault = vault;
    }

    public interface ConnectionResult {
        boolean created();
        long accountId();
    }

    public <T extends ConnectionResult> T verifyAndConnect(long userId, KisCredentials input, Supplier<T> save) {
        return tokens.connect(userId, input, token -> {
            readAll(input, token);
            return save.get();
        });
    }

    public Balance fetch(long id, KisVault.Owner owner, KisVault.Sealed sealed) {
        KisCredentials input = vault.open(owner, sealed);
        for (int attempt = 0; attempt < 2; attempt++) {
            var token = tokens.get(owner.userId(), id, input);
            try {
                return readAll(input, token);
            } catch (TokenExpired e) {
                tokens.reject(owner.userId(), input, token);
            }
        }
        throw invalid();
    }

    private Balance readAll(KisCredentials input, Token token) {
        var cursors = new HashSet<Cursor>();
        var positions = new LinkedHashMap<String, Holding>();
        BigDecimal deposit = null;
        Cursor cursor = new Cursor("", "");
        for (int page = 0; page < 100; page++) {
            Page result = gateway.balance(input, token, cursor.fk(), cursor.nk(), page > 0);
            JsonNode body = result.body();
            if (page == 0) {
                var summary = body.path("output2");
                if (!summary.isArray() || summary.size() != 1) throw invalid();
                deposit = decimal(summary.path(0), "dnca_tot_amt");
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
                    return new Balance(Instant.now(), deposit, List.copyOf(positions.values()));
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
