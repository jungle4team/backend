package com.stock.api.common.exception;

import com.stock.api.common.response.ApiError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        var error = errorFor(ex, status);
        return super.handleExceptionInternal(ex, error, headers, status, request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unexpected(Exception ex, WebRequest request) {
        return handleExceptionInternal(ex, null, new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR, request);
    }

    private ApiError errorFor(Exception ex, HttpStatusCode status) {
        var http = HttpStatus.resolve(status.value());
        String code = http == null ? "HTTP_" + status.value() : http.name();
        if (status.is5xxServerError()) {
            log.error("HTTP {} ({})", status.value(), ex.getClass().getName());
        }
        if (ex instanceof AccessDenied denied) return denied.error();
        if (ex instanceof MethodArgumentNotValidException) {
            return new ApiError(status.value(), "VALIDATION_FAILED", "입력값을 확인해 주세요.");
        }
        String message = switch (status.value()) {
            case 400 -> "요청 형식을 확인해 주세요.";
            case 401 -> "로그인이 필요합니다.";
            case 403 -> "접근 권한이 없습니다.";
            case 404 -> "요청한 대상을 찾을 수 없습니다.";
            case 405 -> "지원하지 않는 요청 방식입니다.";
            case 409 -> "현재 상태에서는 요청을 처리할 수 없습니다.";
            case 415 -> "지원하지 않는 데이터 형식입니다.";
            default -> "요청을 처리하지 못했습니다.";
        };
        return new ApiError(status.value(), code, message);
    }
}
