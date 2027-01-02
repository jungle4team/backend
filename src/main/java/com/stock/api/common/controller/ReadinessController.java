package com.stock.api.common.controller;

import com.stock.api.common.config.ServiceTraffic;
import com.stock.api.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import java.sql.SQLException;
import java.util.Optional;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReadinessController {
    public record Readiness(String status) {}

    private final ServiceTraffic traffic;
    private final Optional<DataSource> database;
    private CompletableFuture<Boolean> inFlight;

    public ReadinessController(ServiceTraffic traffic, Optional<DataSource> database) {
        this.traffic = traffic;
        this.database = database;
    }

    @GetMapping("/api/health/ready")
    @Operation(summary = "트래픽 수신 및 데이터베이스 준비 상태", tags = "공통")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
            description = "요청 수신 가능", useReturnTypeSchema = true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503",
            description = "기동 중, 종료 중 또는 DB 연결 불가", useReturnTypeSchema = true)
    public ResponseEntity<ApiResponse<Readiness>> ready() {
        // Shutdown can begin while the connection pool is busy.
        boolean ready = traffic.accepting() && available() && traffic.accepting();
        return ResponseEntity.status(ready ? 200 : 503).cacheControl(CacheControl.noStore())
                .body(new ApiResponse<>(new Readiness(ready ? "READY" : "NOT_READY")));
    }

    private boolean available() {
        if (database.isEmpty()) return traffic.databaseOptional();
        try {
            // Include pool checkout in the deadline without changing application-wide timeouts.
            return currentCheck(database.get()).get(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException unavailable) {
            return false;
        }
    }

    // A slow pool must not accumulate more DB requests as probes keep arriving.
    private synchronized CompletableFuture<Boolean> currentCheck(DataSource source) {
        if (inFlight == null || inFlight.isDone()) {
            inFlight = CompletableFuture.supplyAsync(() -> {
                try (var connection = source.getConnection()) {
                    return connection.isValid(2);
                } catch (SQLException unavailable) {
                    return false;
                }
            }, Thread::startVirtualThread);
        }
        return inFlight;
    }
}
