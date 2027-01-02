package com.stock.api.analysis;

import com.stock.api.auth.AccountSession;
import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Clock;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/accounts/{accountId}/loss-limit")
@Profile(KisProfiles.ACCOUNT)
class LossLimitController {
    record LossLimitChange(
            @Schema(type = "integer", format = "int64", minimum = "1", requiredMode = Schema.RequiredMode.REQUIRED)
            BigDecimal limitKrw,
            @Schema(type = "integer", format = "int64", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
            BigDecimal expectedVersion) {}

    private final LossLimitService limits;

    LossLimitController(LossLimitService limits) {
        this.limits = limits;
    }

    @GetMapping
    @Operation(summary = "계좌 하루 손실 한도와 오늘의 관측값", tags = "계좌",
            description = "분석용 설정입니다. 실전 주문 제한에 영향을 주지 않습니다. 관측값은 관측 당시 버전 기준입니다.")
    ApiResponse<LossLimitService.Settings> read(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId) {
        return new ApiResponse<>(limits.read(new Binding(session.userId(), accountId)));
    }

    @PutMapping
    @Operation(summary = "계좌 하루 손실 한도 설정", tags = "계좌",
            description = "조회한 latestVersion(최초 0)을 expectedVersion으로 전송합니다. 최초·하향은 즉시, "
                    + "상향은 한국 시간 다음 날 0시부터 적용합니다. 현재 금액을 다시 지정하면 상향 예약을 취소합니다.")
    ApiResponse<LossLimitService.Settings> change(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId,
            @Parameter(required = true, description = "세션 CSRF 토큰")
            @RequestHeader("X-CSRF-TOKEN") String csrf,
            @RequestBody LossLimitChange change) {
        return new ApiResponse<>(limits.change(new Binding(session.userId(), accountId),
                integer(change.expectedVersion), integer(change.limitKrw), Clock.systemUTC()));
    }

    @GetMapping("/history")
    @Operation(summary = "계좌 하루 손실 한도 변경 이력", tags = "계좌",
            description = "요청 버전 역순 10건. 이전 응답의 nextBeforeVersion을 beforeVersion으로 전달합니다. 대체된 예약도 포함합니다.")
    ApiResponse<LossLimitService.History> history(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId, @RequestParam(required = false) Long beforeVersion) {
        return new ApiResponse<>(limits.history(new Binding(session.userId(), accountId), beforeVersion));
    }

    private static long integer(BigDecimal input) {
        if (input == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        try {
            return input.longValueExact();
        } catch (ArithmeticException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }
}
