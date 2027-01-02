package com.stock.api.common.exception;

import com.stock.api.common.response.ApiError;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 외부 응답이나 예외 문구를 노출하지 않고 403 후속 동작을 구분한다. */
public final class AccessDenied extends ResponseStatusException {
    public enum Reason {
        CONSENT_REQUIRED("필수 약관에 동의해 주세요."),
        HISTORY_CONSENT_REQUIRED("계좌 연결 이전의 거래 내역 조회 범위를 확인해 주세요."),
        CSRF_INVALID("요청 확인 정보가 올바르지 않습니다."),
        KIS_AUTH_FAILED("한투 인증 정보를 확인해 주세요.");

        private final String message;

        Reason(String message) {
            this.message = message;
        }
    }

    private final Reason reason;

    public AccessDenied(Reason reason) {
        super(HttpStatus.FORBIDDEN);
        this.reason = reason;
    }

    ApiError error() {
        return new ApiError(403, reason.name(), reason.message);
    }
}
