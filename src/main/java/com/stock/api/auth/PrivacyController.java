package com.stock.api.auth;

import com.stock.api.auth.PrivacyService.Choice;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.MEMBER_ACCOUNT)
@Tag(name = "계좌와 기록 관리", description = "변경 전 로그인 상태와 동의를 확인합니다. 삭제는 /api/auth/privacy에서 해당 안내를 표시하고 확인받은 뒤 요청합니다.")
class PrivacyController {
    private static final String CONFIRM = "X-Confirm-Deletion";
    private final PrivacyService privacy;

    PrivacyController(PrivacyService privacy) {
        this.privacy = privacy;
    }

    @GetMapping("/api/auth/privacy")
    @Operation(summary = "선택 동의와 과거 거래 수집 상태 및 삭제 안내 조회")
    ApiResponse<PrivacyService.Settings> settings(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session) {
        return new ApiResponse<>(privacy.settings(session.userId()));
    }

    @PutMapping("/api/auth/consents/{kind}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "선택 항목 수집에 동의", parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    void consent(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
                 @PathVariable Choice kind) {
        privacy.changeChoice(session.userId(), kind, true);
    }

    @DeleteMapping("/api/auth/consents/{kind}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "해당 항목 동의 철회 및 원본·파생 기록 삭제", parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    void revoke(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
                @PathVariable Choice kind, @RequestHeader(CONFIRM) String confirmation) {
        PrivacyService.revoke(kind).check(confirmation);
        privacy.changeChoice(session.userId(), kind, false);
    }

    @PutMapping("/api/accounts/{accountId}/history-consent")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "계좌 연결 전 최근 1년 거래 조회·수집에 동의", parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    void allowHistory(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
                      @PathVariable long accountId) {
        privacy.history(session.userId(), accountId, true);
    }

    @DeleteMapping("/api/accounts/{accountId}/history-consent")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "계좌 연결 전 거래 수집 철회 및 과거 수집분 삭제", parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    void revokeHistory(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
                       @PathVariable long accountId, @RequestHeader(CONFIRM) String confirmation) {
        PrivacyService.HISTORY.check(confirmation);
        privacy.history(session.userId(), accountId, false);
    }

    @DeleteMapping({"/api/accounts/{accountId}", "/api/accounts/{accountId}/credentials"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "계좌 연결 해제·앱키 삭제 및 해당 계좌 기록 삭제", parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    void disconnect(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
                    @PathVariable long accountId, @RequestHeader(CONFIRM) String confirmation) {
        PrivacyService.DISCONNECT.check(confirmation);
        privacy.disconnect(session.userId(), accountId);
    }

    @DeleteMapping("/api/auth/me")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "회원 탈퇴 및 전체 세션·개인 기록 삭제", parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    void withdraw(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
                  @RequestHeader(CONFIRM) String confirmation) {
        PrivacyService.WITHDRAW.check(confirmation);
        privacy.withdraw(session);
    }
}
