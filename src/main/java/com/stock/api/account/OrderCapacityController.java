package com.stock.api.account;

import com.stock.api.kis.KisProfiles;
import com.stock.api.auth.AccountSession;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile(KisProfiles.ACCOUNT)
class OrderCapacityController {
    record OrderCapacityResponse(long accountId, String environment, Instant fetchedAt, String symbol,
                                 Long limitPriceKrw, BigDecimal buyableAmountKrw,
                                 @Schema(description = "시장가 기준 미수 없는 매수 가능 수량") long buyableQuantity,
                                 long sellableQuantity,
                                 @Schema(description = "지정가 조회 참고값. 단가 생략 시 null이며 전량 매수 검증에 사용하지 않음")
                                 KisReadRequest.LimitReference limitReference) {}

    private final KisAuthenticatedClient client;

    OrderCapacityController(KisAuthenticatedClient client) {
        this.client = client;
    }

    @GetMapping("/api/accounts/{accountId}/order-capacity")
    @Operation(summary = "내 실전계좌의 종목별 매수 가능 금액·수량과 매도 가능 수량 조회", tags = "계좌",
            description = "매수 가능 금액과 수량은 항상 시장가 기준입니다. 지정가 입력 시 참고값을 별도로 제공합니다.")
    ApiResponse<OrderCapacityResponse> get(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable("accountId") long accountId,
            @Parameter(description = "국내주식 영문 대문자·숫자 6자리 코드", example = "0001A0") @RequestParam("symbol") String symbol,
            @Parameter(description = "양의 정수 지정가(원)") @RequestParam(value = "limitPriceKrw", required = false)
            Long limitPriceKrw) {
        KisReadRequest.BuyableAmount request;
        try {
            request = new KisReadRequest.BuyableAmount(symbol, limitPriceKrw);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var buy = client.executeRead(session.userId(), accountId, request);
        var sell = client.executeRead(session.userId(), accountId, new KisReadRequest.SellableQuantity(symbol));
        return new ApiResponse<>(new OrderCapacityResponse(accountId, KisCredentials.REAL, Instant.now(), symbol,
                limitPriceKrw, buy.buyableAmountKrw(), buy.buyableQuantity(), sell.sellableQuantity(),
                buy.limitReference()));
    }
}
