package com.stock.api.agent;

import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.quote.MarketContextService;
import com.stock.api.market.quote.QuoteController.Basis;
import io.swagger.v3.oas.annotations.Operation;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.ACCOUNT)
class MarketContextController {
    private final MarketContextService quotes;

    MarketContextController(MarketContextService quotes) {
        this.quotes = quotes;
    }

    @GetMapping("/api/stocks/{symbol}/market-context")
    @Operation(summary = "AI 응답용 현재가 또는 지정 거래일 종가와 유효성 조회", tags = "시세")
    ApiResponse<MarketContextService.Context> context(@PathVariable String symbol,
            @RequestParam(defaultValue = "KRX") Venue venue, @RequestParam(required = false) LocalDate date,
            @RequestParam(defaultValue = "ORIGINAL") Basis basis) {
        return new ApiResponse<>(quotes.read(symbol, venue, date, basis));
    }
}
