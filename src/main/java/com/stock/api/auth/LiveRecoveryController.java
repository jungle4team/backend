package com.stock.api.auth;

import com.stock.api.common.response.ApiError;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.*;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.execution.ExecutionRecovery.ReviewReason;
import com.stock.api.order.guard.JdbcLiveActions;
import com.stock.api.order.guard.LiveOrderGuard.Mode;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.State;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

/** The caller can request a lookup, never supply broker identifiers, a decision or quantities. */
@RestController
@LiveMonitoring
@RequestMapping("/api/accounts/{accountId}/live-orders")
public final class LiveRecoveryController {
    public record Result(State state, boolean manualReviewRequired, ReviewReason reason) {}

    private final LiveOrderController.Server server;
    private final KisAccountResolver accounts;
    private final KisVault vault;
    private final KisAuthenticatedClient reads;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;
    private final DataSource database;
    private final JdbcLiveActions journal;

    LiveRecoveryController(LiveOrderController.Server server, KisAccountResolver accounts, KisVault vault,
                           KisAuthenticatedClient reads, ObjectMapper json, ApplicationEventPublisher events,
                           DataSource database) {
        this.server = server;
        this.accounts = accounts;
        this.vault = vault;
        this.reads = reads;
        this.json = json;
        this.events = events;
        this.database = database;
        journal = new JdbcLiveActions(database);
    }

    @GetMapping("/{id}")
    ApiResponse<LiveOrderController.Status> get(HttpServletRequest request, @PathVariable long accountId,
                                                 @PathVariable UUID id) {
        var member = (AccountSession) request.getAttribute(AccountSession.ATTRIBUTE);
        var session = request.getSession(false);
        if (member == null || !member.consented() || session == null
                || session.getAttribute(AccountSession.ATTRIBUTE) != member) throw new SecurityException();
        long user = member.userId();
        accounts.requireOwnedAccount(user, accountId);
        var receipt = new KisReceiptCancels(database, reads, server).find(user, accountId, id, true);
        if (receipt.isPresent()) return new ApiResponse<>(receipt.get());
        var entry = journal.find(user, id).orElseThrow(SecurityException::new);
        if (!new BrokerAccount(accountId).equals(entry.command().key().account())) throw new SecurityException();
        return LiveOrderController.response(KisLiveActions.view(entry));
    }

    @PostMapping("/{id}/recover")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "ORDER_UNAVAILABLE. 초안이나 전송 대기 중인 주문이거나 대조할 수 없습니다. 주문을 다시 전송하지 마세요.",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    ApiResponse<Result> recover(HttpServletRequest request, @PathVariable long accountId, @PathVariable UUID id) {
        var login = (AccountSession) request.getAttribute(AccountSession.ATTRIBUTE);
        Runnable checkSession = () -> {
            var session = request.getSession(false);
            if (server.rules().mode() != Mode.LIVE || login == null || !login.consented() || session == null
                    || session.getAttribute(AccountSession.ATTRIBUTE) != login) throw new SecurityException();
        };
        checkSession.run();
        var account = new BrokerAccount(accountId);
        accounts.requireOwnedAccount(login.userId(), accountId);
        var receiptCancel = new KisReceiptCancels(database, reads, server).find(login.userId(), accountId, id, true);
        if (receiptCancel.isPresent()) {
            checkSession.run();
            var state = receiptCancel.get().state();
            if (state == State.DRAFT) throw new IllegalStateException();
            // A matching child may be a separate cancellation from another client. No receipt, no attribution.
            if (state == State.UNKNOWN || state == State.SUBMITTING)
                return new ApiResponse<>(new Result(state, true, ReviewReason.CANCEL_RECEIPT_MISSING));
            return new ApiResponse<>(new Result(state, false, null));
        }
        var entry = journal.find(login.userId(), id).orElseThrow(SecurityException::new);
        if (!account.equals(entry.command().key().account())) throw new SecurityException();
        if (entry.state().confirmed()) return new ApiResponse<>(new Result(entry.state(), false, null));
        // Allow the full five-minute submission window plus a minute for the final broker response.
        if (entry.state() == State.DRAFT || entry.state() == State.SUBMITTING
                && server.clock().instant().isBefore(entry.createdAt().plusSeconds(360)))
            throw new IllegalStateException();

        var scope = new Scope(account, entry.command().tradingDay());
        try (var lease = RecoveryLease.acquire(database, scope, RecoveryLease.Trigger.DIRECT);
             var session = new KisExecutionSession(login.userId(), scope, accounts, vault, reads, json, events, database)) {
            var target = entry;
            if (entry.state() == State.UNKNOWN && entry.reference() == null && server.channels() != null) {
                var receipt = server.channels().acceptedCashReceipt(login.userId(), entry.command());
                if (receipt.isPresent()) target = journal.restoreReceipt(entry, receipt.get(), checkSession);
            }
            var review = session.review(lease, target, checkSession);
            return new ApiResponse<>(new Result(review.state(), !review.state().confirmed(), review.reason()));
        } catch (IOException failure) {
            throw new IllegalStateException();
        }
    }

    @ExceptionHandler(SecurityException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    ApiError denied() { return new ApiError(403, "FORBIDDEN", "주문 권한을 확인해 주세요."); }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    @ResponseStatus(HttpStatus.CONFLICT)
    ApiError conflict() {
        return new ApiError(409, "ORDER_UNAVAILABLE", "대조를 완료하지 못했습니다. 주문을 다시 전송하지 마세요.");
    }
}
