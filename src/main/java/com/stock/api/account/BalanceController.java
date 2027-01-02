package com.stock.api.account;

import com.stock.api.kis.KisProfiles;
import com.stock.api.auth.AccountSession;
import com.stock.api.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.ACCOUNT)
class BalanceController {
    private final BalanceService balances;

    BalanceController(BalanceService balances) {
        this.balances = balances;
    }

    @GetMapping("/api/accounts/{accountId}/balance")
    @Operation(summary = "내 실전계좌 총자산·예수금·D+2 추정 예수금·보유 종목 및 비중 조회", tags = "계좌")
    ApiResponse<BalanceService.BalanceResponse> balance(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable("accountId") long accountId) {
        return new ApiResponse<>(balances.get(session.userId(), accountId));
    }
}
