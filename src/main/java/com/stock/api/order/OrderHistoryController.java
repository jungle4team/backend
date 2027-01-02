package com.stock.api.order;

import com.stock.api.kis.KisProfiles;
import com.stock.api.auth.AccountSession;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.ACCOUNT)
class OrderHistoryController {
    record OrderHistoryResponse(long accountId, String environment, KisOrderHistory history) {}

    private final KisAuthenticatedClient client;
    private final OrderHistoryLinks links;

    OrderHistoryController(KisAuthenticatedClient client, OrderHistoryLinks links) {
        this.links = links;
        this.client = client;
    }

    @GetMapping("/api/accounts/{accountId}/orders/today")
    @Operation(summary = "내 실전계좌의 국내주식 당일 주문 내역 조회", tags = "주문",
            description = "한국 시간 당일 전체 시장 주문과 누적 체결 내역입니다. orderRole로 원주문과 정정·취소 요청을 구분합니다.")
    ApiResponse<OrderHistoryResponse> today(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable("accountId") long accountId) {
        var history = client.executeRead(session.userId(), accountId, new KisReadRequest.TodayOrders());
        return new ApiResponse<>(new OrderHistoryResponse(accountId, KisCredentials.REAL,
                links.attach(session.userId(), accountId, history)));
    }
}
