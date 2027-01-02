package com.stock.api.market;

import com.stock.api.common.response.ApiError;
import com.stock.api.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("!demo")
class StockSearchController {
    private final StockCatalog catalog;

    StockSearchController(StockCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping(value = "/api/stocks", produces = "application/json")
    @Operation(summary = "이름 또는 코드로 국내 종목 검색", tags = "종목",
            description = "활성 종목을 완전 일치, 앞부분 일치, 부분 일치 순으로 검색합니다. 검색어 또는 필터 한 개 이상이 필요합니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "검색 결과",
            useReturnTypeSchema = true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "잘못된 검색어, 필터 또는 결과 수",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "종목 목록 초기 적재 전",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    ApiResponse<List<StockCatalog.Stock>> search(
            @Parameter(description = "종목명 또는 코드 일부(1~100자)", example = "0001A0")
            @RequestParam(value = "query", required = false) String query,
            @Parameter(description = "상장시장") @RequestParam(value = "market", required = false) KisStockMaster.Market market,
            @Parameter(description = "종목 유형", example = "ETF")
            @RequestParam(value = "stockType", required = false) KisStockMaster.StockType stockType,
            @Parameter(description = "섹터 코드", example = "SEMICONDUCTOR")
            @RequestParam(value = "sectorCode", required = false) String sectorCode,
            @Parameter(description = "결과 수(1~100)") @RequestParam(value = "limit", defaultValue = "20") int limit,
            @Parameter(description = "건너뛸 결과 수(0 이상)") @RequestParam(value = "offset", defaultValue = "0") int offset) {
        try {
            return new ApiResponse<>(catalog.search(query, limit, offset, market, stockType, sectorCode));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }
}
