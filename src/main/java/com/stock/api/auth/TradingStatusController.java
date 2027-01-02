package com.stock.api.auth;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.ExecutionFeedStatus;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import com.stock.api.order.guard.LiveOrderGuard;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** UI snapshot only. Draft and dispatch still validate the account, market and order independently. */
@RestController
record TradingStatusController(Optional<Live> live) {
    enum Mode { LIVE, DISABLED }
    enum Reason { LIVE_DISABLED, ACCOUNT_REQUIRED, MULTIPLE_ACCOUNTS, ORDER_LOCKED, NO_PERMISSION, READY }

    record TradingStatus(Mode mode, Long accountId, boolean accountConnected, boolean orderEnabled,
                         boolean orderLocked, boolean executionFeedConnected, ExecutionFeedStatus.Snapshot executionFeed,
                         Reason reason,
                         @JsonInclude(JsonInclude.Include.NON_NULL) InstrumentPermission instrument) {}

    @Schema(description = "당일 종목·거래소 권한과 주문당 수량 상한. 장 운영 여부와 실제 주문 가능 수량은 별도 확인")
    record InstrumentPermission(String symbol, Venue venue, boolean permitted, long maxQuantity) {
        static InstrumentPermission requested(String symbol, String venue) {
            if (symbol == null && venue == null) return null;
            if (!StockSymbol.valid(symbol) || venue == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            try {
                return new InstrumentPermission(symbol, Venue.valueOf(venue), false, 0);
            } catch (IllegalArgumentException invalid) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
        }
    }

    record Live(LiveOrderController.Server server, KisAccountResolver accounts, Optional<ExecutionFeedStatus> feed) {
        TradingStatus read(AccountSession member, InstrumentPermission instrument) {
            if (member == null || !member.consented()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            long user = member.userId();
            var ids = accounts.activeCandidates(user);
            boolean idle = member.ordersLocked();
            if (!server.dispatchEnabled()) {
                Long account = ids.size() == 1 && accounts.active(user, ids.getFirst()) ? ids.getFirst() : null;
                var snapshot = account == null ? ExecutionFeedStatus.Snapshot.IDLE
                        : feed.map(f -> f.snapshot(user, account)).orElse(ExecutionFeedStatus.Snapshot.IDLE);
                return new TradingStatus(Mode.DISABLED, account, account != null, false, idle,
                        snapshot.connected(), snapshot, Reason.LIVE_DISABLED, instrument);
            }
            if (ids.size() > 1)
                return new TradingStatus(Mode.LIVE, null, true, false, idle, false, ExecutionFeedStatus.Snapshot.IDLE, Reason.MULTIPLE_ACCOUNTS, instrument);
            if (ids.isEmpty() || !accounts.active(user, ids.getFirst()))
                return new TradingStatus(Mode.LIVE, null, false, false, idle, false, ExecutionFeedStatus.Snapshot.IDLE, Reason.ACCOUNT_REQUIRED, instrument);

            long id = ids.getFirst();
            var account = new BrokerAccount(id);
            var snapshot = feed.map(status -> status.snapshot(user, id)).orElse(ExecutionFeedStatus.Snapshot.IDLE);
            Reason reason = idle ? Reason.ORDER_LOCKED
                    : server.rules().locked(user, account) ? Reason.NO_PERMISSION : Reason.READY;
            if (reason == Reason.READY && instrument != null && instrument.venue() != Venue.INTEGRATED
                    && (instrument.venue() == Venue.KRX || server.rules().manualLimits())) {
                var today = LocalDate.now(server.clock().withZone(ZoneId.of("Asia/Seoul")));
                var key = new MarketKey(instrument.symbol(), instrument.venue(), today);
                var limits = server.rules().limits(user, account, key, 0);
                if (limits.allowed() && limits.maxQuantity() > 0)
                    instrument = new InstrumentPermission(key.symbol(), key.venue(), true, limits.maxQuantity());
            }
            return new TradingStatus(Mode.LIVE, id, true, reason == Reason.READY, idle, snapshot.connected(), snapshot, reason, instrument);
        }
    }

    @GetMapping("/api/trading/status")
    @Operation(summary = "실전 주문 활성화, 본인 계좌 권한 및 개인 체결통보 구독 상태 조회",
            description = "symbol 및 venue를 함께 지정하면 instrument에 당일 종목별 주문 권한을 추가합니다. orderEnabled는 계좌 기준입니다.")
    ApiResponse<TradingStatus> status(HttpServletResponse response,
            @Parameter(description = "종목 코드 6자리. venue와 함께 지정", example = "010140")
            @RequestParam(name = "symbol", required = false) String symbol,
            @Parameter(description = "INTEGRATED는 조회 전용", schema = @Schema(implementation = Venue.class))
            @RequestParam(name = "venue", required = false) String venue,
            @Parameter(hidden = true) @RequestAttribute(name = AccountSession.ATTRIBUTE, required = false)
            AccountSession member) {
        response.setHeader("Cache-Control", "no-store");
        var instrument = InstrumentPermission.requested(symbol, venue);
        if (live.isEmpty() || live.get().server().rules().mode() != LiveOrderGuard.Mode.LIVE)
            return new ApiResponse<>(new TradingStatus(Mode.DISABLED, null, false, false, false, false,
                    ExecutionFeedStatus.Snapshot.IDLE, Reason.LIVE_DISABLED, instrument));
        return new ApiResponse<>(live.get().read(member, instrument));
    }
}
