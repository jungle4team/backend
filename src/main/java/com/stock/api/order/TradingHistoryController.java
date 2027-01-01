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
    enum Source { BROKER, STORED }
    record PeriodOrderResponse(long accountId, String environment, LocalDate from, LocalDate to,
                               Source source, Instant fetchedAt, List<KisOrderHistory.Entry> orders) {}
    record PeriodProfitResponse(long accountId, String environment, LocalDate from, LocalDate to,
                                Source source, Instant fetchedAt, KisPeriodProfit.ProfitTotals totals,
                                List<KisPeriodProfit.DailyProfit> daily, List<KisPeriodProfit.SymbolProfit> bySymbol,
                                List<KisPeriodProfit.Trade> trades) {}

    private final KisAuthenticatedClient client;
    private final KisAccountResolver accounts;
    private final OrderHistoryLinks links;
    private final TradingHistoryStore store;

    TradingHistoryController(KisAuthenticatedClient client, KisAccountResolver accounts, OrderHistoryLinks links,
                             TradingHistoryStore store) {
        this.client = client;
        this.accounts = accounts;
        this.links = links;
        this.store = store;
    }

    @GetMapping("/orders")
    @Operation(summary = "국내주식 기간별 주문과 누적 체결 조회", tags = "주문",
            description = "한국 날짜 양끝 포함 최대 366일. 전체 기간이 저장돼 있으면 STORED, 아니면 한투에서 전 기간을 조회합니다(BROKER). 주문별 누계입니다.")
    ApiResponse<PeriodOrderResponse> orders(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId, @RequestParam LocalDate from, @RequestParam LocalDate to,
            @RequestParam(required = false) String symbol, @RequestParam(required = false) KisOrderHistory.Side side,
            @RequestParam(required = false) KisOrderHistory.Status status) {
        var query = new KisReadRequest.PeriodOrders(period(from, to, symbol));
        requireAccess(session, accountId, from);
        var saved = store.orders(accountId, from, to, symbol);
        var orders = saved.map(TradingHistoryStore.Saved::data)
                .orElseGet(() -> client.executeRead(session.userId(), accountId, query));
        var fetchedAt = saved.map(TradingHistoryStore.Saved::checkedAt).orElseGet(Instant::now);
        var filtered = orders.stream().filter(o -> side == null || o.side() == side)
                .filter(o -> status == null || o.status() == status).toList();
        var result = links.attachPeriod(session.userId(), accountId, from, to, filtered);
        requireAccess(session, accountId, from);
        return new ApiResponse<>(new PeriodOrderResponse(accountId, KisCredentials.REAL, from, to,
                saved.isPresent() ? Source.STORED : Source.BROKER, fetchedAt, result));
    }

    @GetMapping("/trade-profits")
    @Operation(summary = "국내주식 기간별 매매 내역과 실현손익 조회", tags = "계좌",
            description = "한국 날짜 양끝 포함 최대 366일. 저장이 완료된 기간은 STORED, 나머지는 BROKER입니다. 수수료·세금은 별도 항목입니다.")
    ApiResponse<PeriodProfitResponse> profits(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId, @RequestParam LocalDate from, @RequestParam LocalDate to,
            @RequestParam(required = false) String symbol) {
        var query = new KisReadRequest.PeriodProfits(period(from, to, symbol));
        requireAccess(session, accountId, from);
        var saved = store.profits(accountId, from, to, symbol);
        var result = saved.map(TradingHistoryStore.Saved::data)
                .orElseGet(() -> client.executeRead(session.userId(), accountId, query));
        var fetchedAt = saved.map(TradingHistoryStore.Saved::checkedAt).orElseGet(Instant::now);
        requireAccess(session, accountId, from);
        return new ApiResponse<>(new PeriodProfitResponse(accountId, KisCredentials.REAL, from, to,
                saved.isPresent() ? Source.STORED : Source.BROKER, fetchedAt, result.totals(), result.daily(),
                result.bySymbol(), result.trades()));
    }

    private static TradingPeriod period(LocalDate from, LocalDate to, String symbol) {
        try {
            return new TradingPeriod(from, to, symbol);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    private void requireAccess(AccountSession session, long accountId, LocalDate from) {
        accounts.historyScope(new KisAccountResolver.Binding(session.userId(), accountId), false).require(from);
    }
}
