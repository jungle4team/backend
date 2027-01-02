package com.stock.api.auth;

import com.stock.api.common.response.ApiError;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("google & (local | prod) & !demo")
class SignupController {
    private final SignupService signup;
    private final MemberSessions sessions;

    SignupController(SignupService signup, MemberSessions sessions) {
        this.sessions = sessions;
        this.signup = signup;
    }

    @PostMapping("/api/auth/signup")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "구글 회원가입 완료", tags = "인증",
            description = "/api/auth/me의 termsVersion에 해당하는 약관을 제시합니다. svc, risk는 필수입니다. "
                    + "저장 후 /api/auth/me에서 새 CSRF 토큰과 프로필을 조회하세요.",
            parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    @ApiResponse(responseCode = "204", description = "가입 완료")
    @ApiResponse(responseCode = "400", description = "약관 버전 불일치, 동의 또는 프로필 오류", content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "401", description = "세션이 없거나 가입 상태가 달라져 재로그인 필요",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "403", description = "CSRF_INVALID", content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "409", description = "이미 가입한 회원", content = @Content(schema = @Schema(implementation = ApiError.class)))
    void register(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession member,
                  @RequestBody SignupService.Signup input, HttpServletRequest request) {
        signup.register(member.userId(), input);
        request.changeSessionId();
        sessions.bind(request.getSession(false), member.userId(), true);
    }
}
