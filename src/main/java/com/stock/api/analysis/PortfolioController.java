package com.stock.api.analysis;

import com.stock.api.analysis.PortfolioCalculator.PortfolioResponse;
import com.stock.api.analysis.PortfolioService.PortfolioRequest;
import com.stock.api.auth.AccountSession;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import java.math.BigDecimal;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.ACCOUNT)
@RequestMapping("/api/accounts/{accountId}/portfolio")
class PortfolioController {
    private final PortfolioService portfolios;

    PortfolioController(PortfolioService portfolios) {
        this.portfolios = portfolios;
    }

    @GetMapping
    @Operation(summary = "총자산 대비 종목·업종·현금 비중 조회", tags = "계좌",
            description = "before에 현재 구성을 반환합니다. 현금은 D+2 추정 예수금이며 매수 가능액은 별도로 조회합니다.")
    ApiResponse<PortfolioResponse> current(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable("accountId") long accountId,
            @Parameter(description = "업종 상한 0~100%, 소수 둘째 자리까지. 초과 여부만 표시", example = "45")
            @RequestParam(value = "sectorLimitPct", required = false) BigDecimal limit) {
        return new ApiResponse<>(portfolios.current(session.userId(), accountId, limit));
    }

    @PostMapping("/simulations")
    @Operation(summary = "보유 종목 추가 매수 가정 전후 비중 비교", tags = "계좌",
            description = "동일 잔고의 현재가를 고정하고 수수료·세금을 제외합니다. 주문·체결·분석 이력을 생성하지 않습니다.",
            parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    ApiResponse<PortfolioResponse> simulate(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable("accountId") long accountId, @RequestBody PortfolioRequest request) {
        return new ApiResponse<>(portfolios.simulate(session.userId(), accountId, request));
    }
}
