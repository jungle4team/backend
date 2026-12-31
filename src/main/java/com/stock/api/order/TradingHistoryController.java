package com.stock.api.order;

import com.stock.api.auth.AccountSession;
import com.stock.api.auth.KisAccountResolver;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.*;
import com.stock.api.kis.KisReadRequest.TradingPeriod;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("local & !prod & !demo")
@RequestMapping("/api/accounts/{accountId}")
class TradingHistoryController {
    record PeriodOrderResponse(long accountId, String environment, LocalDate from, LocalDate to,
                               Instant fetchedAt, List<KisOrderHistory.Entry> orders) {}
    record PeriodProfitResponse(long accountId, String environment, LocalDate from, LocalDate to,
                                Instant fetchedAt, KisPeriodProfit.ProfitTotals totals,
                                List<KisPeriodProfit.DailyProfit> daily, List<KisPeriodProfit.SymbolProfit> bySymbol,
                                List<KisPeriodProfit.Trade> trades) {}

    private final KisAuthenticatedClient client;
    private final KisAccountResolver accounts;
    private final OrderHistoryLinks links;

    TradingHistoryController(KisAuthenticatedClient client, KisAccountResolver accounts, OrderHistoryLinks links) {
        this.client = client;
        this.accounts = accounts;
        this.links = links;
    }

    @GetMapping("/orders")
    @Operation(summary = "국내주식 기간별 주문과 누적 체결 조회", tags = "주문",
            description = "한국 날짜 기준 양끝 포함 최대 366일. 주문시각 최신순이며 개별 체결 시각을 제공하지 않습니다.")
    ApiResponse<PeriodOrderResponse> orders(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId, @RequestParam LocalDate from, @RequestParam LocalDate to,
            @RequestParam(required = false) String symbol, @RequestParam(required = false) KisOrderHistory.Side side,
            @RequestParam(required = false) KisOrderHistory.Status status) {
        var query = new KisReadRequest.PeriodOrders(period(from, to, symbol));
        var orders = client.executeRead(session.userId(), accountId, query);
        var fetchedAt = Instant.now();
        var filtered = orders.stream().filter(o -> side == null || o.side() == side)
                .filter(o -> status == null || o.status() == status).toList();
        var result = links.attachPeriod(session.userId(), accountId, from, to, filtered);
        requireActive(session, accountId);
        return new ApiResponse<>(new PeriodOrderResponse(accountId, KisCredentials.REAL, from, to, fetchedAt, result));
    }

    @GetMapping("/trade-profits")
    @Operation(summary = "국내주식 기간별 매매 내역과 실현손익 조회", tags = "계좌",
            description = "한국 날짜 기준 양끝 포함 최대 366일. 증권사 매매일·종목별 손익과 일별·기간 합계를 반환합니다. 수수료·세금은 별도 항목입니다.")
    ApiResponse<PeriodProfitResponse> profits(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId, @RequestParam LocalDate from, @RequestParam LocalDate to,
            @RequestParam(required = false) String symbol) {
        var query = new KisReadRequest.PeriodProfits(period(from, to, symbol));
        var result = client.executeRead(session.userId(), accountId, query);
        var fetchedAt = Instant.now();
        requireActive(session, accountId);
        return new ApiResponse<>(new PeriodProfitResponse(accountId, KisCredentials.REAL, from, to, fetchedAt,
                result.totals(), result.daily(), result.bySymbol(), result.trades()));
    }

    private static TradingPeriod period(LocalDate from, LocalDate to, String symbol) {
        try {
            return new TradingPeriod(from, to, symbol);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    private void requireActive(AccountSession session, long accountId) {
        if (!accounts.active(session.userId(), accountId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
