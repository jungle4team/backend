package com.stock.api.account;

import com.stock.api.kis.KisProfiles;
import com.stock.api.kis.KisBalanceClient;
import com.stock.api.kis.KisCredentials;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile(KisProfiles.ACCOUNT)
public class BalanceService {
    public record BalanceResponse(
            long accountId, String environment, Instant fetchedAt,
            @Schema(description = "조회 시점 예수금(원)", example = "1250000")
            BigDecimal depositKrw,
            @Schema(description = "국내주식 D+2 추정 예수금(원). 매수·출금 가능 금액과 구분", example = "1200000")
            BigDecimal d2EstimatedDepositKrw,
            @Schema(description = "국내주식 계좌 총평가금액(원)") BigDecimal totalAssetsKrw,
            @Schema(description = "국내주식 계좌 순자산금액(원). 한투 미제공 시 null", nullable = true)
            BigDecimal netAssetsKrw,
            @Schema(description = "보유 종목 매입금액 합계(원)") BigDecimal totalPurchaseAmountKrw,
            @Schema(description = "보유 종목 평가금액 합계(원)") BigDecimal holdingsValueKrw,
            @Schema(description = "보유 종목 평가손익 합계(원)") BigDecimal evaluationPnlKrw,
            List<KisBalanceClient.Holding> holdings) {}

    private final KisBalanceClient client;

    BalanceService(KisBalanceClient client) {
        this.client = client;
    }

    public BalanceResponse get(long userId, long accountId) {
        var result = client.fetch(userId, accountId);
        return new BalanceResponse(accountId, KisCredentials.REAL, result.fetchedAt(),
                result.depositKrw(), result.d2EstimatedDepositKrw(), result.totalAssetsKrw(),
                result.netAssetsKrw(), result.totalPurchaseAmountKrw(), result.holdingsValueKrw(),
                result.evaluationPnlKrw(), result.holdings());
    }
}
