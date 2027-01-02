package com.stock.api.auth;

import com.stock.api.common.response.ApiError;
import com.stock.api.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("google & !demo")
@RequestMapping("/api/auth")
class AuthController {
    private final SignupService signup;
    private final SignupTerms terms;

    AuthController(SignupService signup, SignupTerms terms) {
        this.signup = signup;
        this.terms = terms;
    }

    enum NextStep { AGREEMENTS, STOCK }
    record MyStatus(long userId, boolean registered, NextStep nextStep, boolean kisConnected,
                    boolean orderLocked, String csrfToken,
                    @Schema(description = "현재 가입 시 제시할 약관 버전") String termsVersion,
                    SignupService.MemberProfile profile) {
        @Override public String toString() { return "MyStatus[redacted]"; }
    }

    @GetMapping("/me")
    @Operation(summary = "내 로그인 및 가입 상태 조회", tags = "인증",
            description = "세션 쿠키로 조회합니다. csrfToken은 변경 요청의 X-CSRF-TOKEN 헤더에 사용합니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "현재 회원 상태",
            useReturnTypeSchema = true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "세션이 없거나 가입 상태가 달라져 재로그인 필요",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    ApiResponse<MyStatus> me(@Parameter(hidden = true) @RequestAttribute(AccountAccessConfig.USER) User user,
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session) {
        boolean registered = user.status() == User.Status.ACTIVE;
        return new ApiResponse<>(new MyStatus(user.getId(), registered,
                registered ? NextStep.STOCK : NextStep.AGREEMENTS, user.kisConnected(), true, session.csrfToken(),
                terms.version(), registered ? signup.profile(user.getId()) : null));
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "현재 세션 로그아웃", tags = "인증",
            parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    @ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "세션 무효화"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "세션이 없거나 가입 상태가 달라져 재로그인 필요",
                content = @Content(schema = @Schema(implementation = ApiError.class))),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "CSRF_INVALID",
                content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    void logout(HttpServletRequest request) {
        request.getSession(false).invalidate();
    }
}
