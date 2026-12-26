package com.stock.api.kis;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** 한투 실전계좌 조회 전용. HTTP 응답이나 로그에 전달하지 않는다. */
public record KisCredentials(
        @Schema(allowableValues = REAL, example = REAL) @NotNull @Pattern(regexp = REAL) String environment,
        @NotNull @Pattern(regexp = "[!-~]{1,256}") String appKey,
        @NotNull @Pattern(regexp = "[!-~]{1,512}") String appSecret,
        @NotNull @Pattern(regexp = "[0-9]{8}") String accountNumber,
        @NotNull @Pattern(regexp = "[0-9]{2}") String productCode,
        @NotNull @Pattern(regexp = "[!-~]{1,64}") String htsId) {

    public static final String REAL = "REAL";

    @Override
    public String toString() {
        return "KisCredentials[redacted]";
    }
}
