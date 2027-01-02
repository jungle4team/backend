package com.stock.api.screener;

import com.stock.api.auth.AccountSession;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import com.stock.api.screener.HoldingScreenService.HoldingScreenResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.context.annotation.Profile;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.ACCOUNT)
class HoldingScreenController {
    private final HoldingScreenService service;

    HoldingScreenController(HoldingScreenService service) {
        this.service = service;
    }

    @GetMapping("/api/accounts/{accountId}/holdings/screen")
    @Operation(summary = "보유 종목 조건검색", tags = "계좌",
            description = """
                    gt, gte, eq, lte, lt 중 하나와 값을 콜론으로 연결합니다. 최소 한 조건이 필요합니다.
                    같은 항목은 하한과 상한으로 두 번 지정할 수 있으며 모든 조건을 만족해야 합니다.
                    등락률 단독은 잔고를 사용하고, 시총·거래대금 조건은 KRX 현재가로 10종목씩 확인합니다.
                    quoteAsOf가 없으면 quoteFetchedAt을 조회 시각으로 표시합니다.
                    """,
            parameters = {
                    @Parameter(name = "marketCapKrw", in = ParameterIn.QUERY, description = "시가총액(원), 예시 gte:100000000000000",
                            array = @ArraySchema(maxItems = 2, schema = @Schema(type = "string"))),
                    @Parameter(name = "dayChangePct", in = ParameterIn.QUERY, description = "전일 대비 등락률(%), 예시 lte:-1.2",
                            array = @ArraySchema(maxItems = 2, schema = @Schema(type = "string"))),
                    @Parameter(name = "tradingValueKrw", in = ParameterIn.QUERY, description = "누적 거래대금(원), 예시 gt:30000000000",
                            array = @ArraySchema(maxItems = 2, schema = @Schema(type = "string"))),
                    @Parameter(name = "afterSymbol", in = ParameterIn.QUERY, description = "직전 응답의 nextAfterSymbol",
                            schema = @Schema(type = "string", pattern = "^[0-9A-Z]{6}$"))
            })
    ApiResponse<HoldingScreenResponse> screen(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable("accountId") long accountId,
            @Parameter(hidden = true) @RequestParam MultiValueMap<String, String> params) {
        return new ApiResponse<>(service.screen(session.userId(), accountId, HoldingFilters.parse(params)));
    }
}
