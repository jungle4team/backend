package com.stock.api.account;

import com.stock.api.kis.KisBalanceClient;
import com.stock.api.kis.KisCredentials;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("local & !prod")
public class BalanceService {
    public record BalanceResponse(
            long accountId, String environment, Instant fetchedAt,
            @Schema(description = "조회 시점 예수금(원)", example = "1250000")
            BigDecimal depositKrw,
            @Schema(description = "국내주식 D+2 추정 예수금(원). 매수·출금 가능 금액과 구분", example = "1200000")
            BigDecimal d2EstimatedDepositKrw,
            List<KisBalanceClient.Holding> holdings) {}

    private final KisBalanceClient client;

    BalanceService(KisBalanceClient client) {
        this.client = client;
    }

    public BalanceResponse get(long userId, long accountId) {
        var result = client.fetch(userId, accountId);
        return new BalanceResponse(accountId, KisCredentials.REAL, result.fetchedAt(),
                result.depositKrw(), result.d2EstimatedDepositKrw(), result.holdings());
    }
}
