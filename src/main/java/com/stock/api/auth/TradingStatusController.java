package com.stock.api.auth;

import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.ExecutionFeedStatus;
import com.stock.api.order.guard.LiveOrderGuard;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletResponse;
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
                         boolean orderLocked, boolean executionFeedConnected, Reason reason) {}

    record Live(LiveOrderController.Rules rules, KisAccountResolver accounts, Optional<ExecutionFeedStatus> feed) {
        TradingStatus read(AccountSession member) {
            if (member == null || !member.consented()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            long user = member.userId();
            var ids = accounts.activeCandidates(user);
            boolean idle = member.ordersLocked();
            if (ids.size() > 1)
                return new TradingStatus(Mode.LIVE, null, true, false, idle, false, Reason.MULTIPLE_ACCOUNTS);
            if (ids.isEmpty() || !accounts.active(user, ids.getFirst()))
                return new TradingStatus(Mode.LIVE, null, false, false, idle, false, Reason.ACCOUNT_REQUIRED);

            long id = ids.getFirst();
            boolean connected = feed.map(status -> status.connected(user, id)).orElse(false);
            Reason reason = idle ? Reason.ORDER_LOCKED
                    : rules.locked(user, new BrokerAccount(id)) ? Reason.NO_PERMISSION : Reason.READY;
            return new TradingStatus(Mode.LIVE, id, true, reason == Reason.READY, idle, connected, reason);
        }
    }

    @GetMapping("/api/trading/status")
    @Operation(summary = "실전 주문 활성화, 본인 계좌 권한 및 개인 체결통보 구독 상태 조회")
    ApiResponse<TradingStatus> status(HttpServletResponse response,
            @Parameter(hidden = true) @RequestAttribute(name = AccountSession.ATTRIBUTE, required = false)
            AccountSession member) {
        response.setHeader("Cache-Control", "no-store");
        if (live.isEmpty() || live.get().rules().mode() != LiveOrderGuard.Mode.LIVE)
            return new ApiResponse<>(new TradingStatus(Mode.DISABLED, null, false, false, false, false,
                    Reason.LIVE_DISABLED));
        return new ApiResponse<>(live.get().read(member));
    }
}
