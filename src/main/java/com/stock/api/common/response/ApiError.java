package com.stock.api.common.response;

/** status는 HTTP 상태와 같고, 클라이언트는 code로 오류를 구분한다. */
public record ApiError(int status, String code, String message,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String reason) {
    public ApiError(int status, String code, String message) { this(status, code, message, null); }
}
