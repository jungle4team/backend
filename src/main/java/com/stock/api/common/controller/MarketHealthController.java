package com.stock.api.common.controller;

import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import com.stock.api.market.stream.MarketFeedHealth;
import io.swagger.v3.oas.annotations.Operation;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile(KisProfiles.ACCOUNT)
public class MarketHealthController {
    private final String provider;
    private final Optional<MarketFeedHealth> health;

    public MarketHealthController(@Value("${market.provider:kis}") String provider, Optional<MarketFeedHealth> health) {
        this.provider = provider.toUpperCase(java.util.Locale.ROOT);
        this.health = health;
    }

    public record Report(String provider, MarketFeedHealth.Snapshot feed) {}

    @GetMapping("/api/health/market")
    @Operation(summary = "공용 시세 연결과 마지막 체결·호가 수신 상태", tags = "공통")
    public ResponseEntity<ApiResponse<Report>> market() {
        var current = health.map(MarketFeedHealth::snapshot)
                .orElseGet(() -> new MarketFeedHealth.Snapshot(MarketFeedHealth.State.DISABLED));
        return ResponseEntity.status(current.available() ? 200 : 503).cacheControl(CacheControl.noStore())
                .body(new ApiResponse<>(new Report(provider, current)));
    }
}
