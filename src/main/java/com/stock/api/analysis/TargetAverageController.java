package com.stock.api.analysis;

import com.stock.api.analysis.TargetAverageService.TargetAverageResponse;
import com.stock.api.auth.AccountSession;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.ACCOUNT)
class TargetAverageController {
    private final TargetAverageService targets;

    TargetAverageController(TargetAverageService targets) {
        this.targets = targets;
    }

    @GetMapping("/api/accounts/{accountId}/target-average")
    @Operation(summary = "보유 종목의 목표 평단에 필요한 최소 추가 매수 수량·금액 계산", tags = "계좌",
            description = "수수료·세금 제외, 동일 단가 전량 매수 가정입니다. 매수 가능 여부를 확인하거나 주문을 생성하지 않습니다.")
    ApiResponse<TargetAverageResponse> get(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable("accountId") long accountId,
            @Parameter(description = "보유 종목 코드(영문 대문자·숫자 6자리)", example = "005930")
            @RequestParam("symbol") String symbol,
            @Parameter(description = "목표 평단(원), 양수, 정수부 최대 16자리·소수부 최대 8자리", example = "90000")
            @RequestParam("targetAveragePriceKrw") String target,
            @Parameter(description = "가정 매수가(원), 양의 정수 최대 16자리. 생략 시 잔고 현재가", example = "80000")
            @RequestParam(value = "assumedPriceKrw", required = false) String assumed) {
        return new ApiResponse<>(targets.get(session.userId(), accountId, symbol, target, assumed));
    }
}
