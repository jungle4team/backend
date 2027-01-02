package com.stock.api.common.controller;

import com.stock.api.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    @GetMapping({"/api/health", "/api/health/live"})
    @Operation(summary = "서버 상태 확인", tags = "공통")
    public ApiResponse<HealthResponse> health() {
        return new ApiResponse<>(new HealthResponse("ok"));
    }

    public record HealthResponse(String status) {}
}
