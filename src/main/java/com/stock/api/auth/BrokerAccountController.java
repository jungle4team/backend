package com.stock.api.auth;

import com.stock.api.kis.KisProfiles;
import com.stock.api.auth.BrokerAccountService.Summary;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisCredentials;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.ACCOUNT)
@RequestMapping("/api/accounts")
class BrokerAccountController {
    private final BrokerAccountService accounts;

    BrokerAccountController(BrokerAccountService accounts) {
        this.accounts = accounts;
    }

    @PostMapping
    @Operation(summary = "한투 실전계좌 연결", tags = "계좌",
            parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    ResponseEntity<ApiResponse<Summary>> connect(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @Valid @RequestBody KisCredentials input) {
        var result = accounts.connect(session.userId(), input);
        return ResponseEntity.status(result.created() ? 201 : 200)
                .body(new ApiResponse<>(Summary.connected(result.accountId())));
    }

    @GetMapping
    @Operation(summary = "내 한투 실전계좌 목록", tags = "계좌")
    ApiResponse<List<Summary>> list(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session) {
        return new ApiResponse<>(accounts.list(session.userId()));
    }
}
