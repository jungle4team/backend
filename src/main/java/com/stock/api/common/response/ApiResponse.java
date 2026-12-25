package com.stock.api.common.response;

import java.util.Objects;

/** 브라우저에 반환하는 JSON 성공 본문. 본문이 없는 성공은 HTTP 204로 응답한다. */
public record ApiResponse<T>(T data) {
    public ApiResponse {
        Objects.requireNonNull(data, "본문 없는 성공은 204를 사용하세요.");
    }
}
