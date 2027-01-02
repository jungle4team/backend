package com.stock.api.kis;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("local & !prod & !demo")
public class KisBalanceClient {
    public record Holding(String symbol, String name, long quantity, BigDecimal averagePriceKrw,
                          @Schema(description = "개별 종목 매입금액(원)") BigDecimal purchaseAmountKrw,
                          BigDecimal currentPriceKrw, BigDecimal dayChangePct, BigDecimal evaluationPnlKrw,
                          BigDecimal returnPct, BigDecimal evaluationAmountKrw,
                          @Schema(description = "총평가금액 대비 종목 비중(%). 총평가금액이 0 이하면 null")
                          BigDecimal weightPct) {}
    public record Balance(Instant fetchedAt, BigDecimal depositKrw, BigDecimal d2EstimatedDepositKrw,
                          BigDecimal totalAssetsKrw, BigDecimal netAssetsKrw, BigDecimal totalPurchaseAmountKrw,
                          BigDecimal holdingsValueKrw, BigDecimal evaluationPnlKrw, List<Holding> holdings) {}
    private final KisGateway gateway;
    private final KisTokenProvider tokens;
    private final KisAuthenticatedClient client;

    public KisBalanceClient(KisGateway gateway, KisTokenProvider tokens, KisAuthenticatedClient client) {
        this.gateway = gateway;
        this.tokens = tokens;
        this.client = client;
    }

    public interface ConnectionResult {
        boolean created();
        long accountId();
    }

    public <T extends ConnectionResult> T verifyAndConnect(long userId, KisCredentials input, Supplier<T> save) {
        return tokens.connect(userId, input, token -> {
            new KisReadSession(gateway, input, token).balance();
            return save.get();
        });
    }

    public Balance fetch(long userId, long accountId) {
        return client.executeRead(userId, accountId, new KisReadRequest.Balance());
    }
}
