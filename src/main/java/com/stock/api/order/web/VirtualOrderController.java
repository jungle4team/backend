package com.stock.api.order.web;

import com.stock.api.common.response.ApiError;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.order.application.OrderDraft.Terms;
import com.stock.api.order.application.OrderJournal.Entry;
import com.stock.api.order.application.OrderJournal.StatusEvent;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.port.OrderGateway.*;
import io.swagger.v3.oas.annotations.Operation;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Requires an authenticated Access implementation and CSRF protection in the hosting application. */
@RestController
@Profile(ReplayConfiguration.PROFILE)
@RequestMapping("/api/virtual-orders")
public final class VirtualOrderController {
    public record Approval(Terms terms, boolean confirmed) {}
    public record View(UUID id, Terms terms, Instant expiresAt, State state, boolean cancelPending,
                       long filledQuantity, long remainingQuantity, List<Execution> executions, Rejection rejection,
                       long expectedAmount, BigDecimal projectedWeightPercent) {
        public View(UUID id, Terms terms, Instant expiresAt, State state, boolean cancelPending,
                    long filledQuantity, long remainingQuantity, List<Execution> executions, Rejection rejection) {
            this(id, terms, expiresAt, state, cancelPending, filledQuantity, remainingQuantity, executions,
                    rejection, Math.multiplyExact(terms.limitPrice(), terms.quantity()), null);
        }

        static View of(Entry e) {
            var d = e.draft();
            var o = d.order();
            var terms = new Terms(o.key().clientOrderId(), o.symbol(), o.side(), o.limitPrice(), o.quantity());
            var r = e.receipt();
            return new View(d.id(), terms, d.expiresAt(), e.state(), e.cancelPending(),
                    r == null ? 0 : r.filledQuantity(), r == null ? 0 : r.remainingQuantity(),
                    r == null ? List.of() : r.executions(), r == null ? null : r.rejection().orElse(null),
                    d.expectedAmount(), d.projectedWeightPercent());
        }
    }

    private final VirtualOrderService service;

    public VirtualOrderController(VirtualOrderService service) { this.service = service; }

    @PostMapping("/drafts")
    @Operation(summary = "가상 지정가 주문 초안 생성", tags = "가상 주문")
    public ApiResponse<View> draft(@RequestBody Terms terms) {
        return new ApiResponse<>(View.of(service.draft(Terms.validate(terms))));
    }

    @PostMapping("/{id}/submit")
    @Operation(summary = "최종 확인한 가상 주문 제출", tags = "가상 주문")
    public ApiResponse<View> submit(@PathVariable UUID id, @RequestBody Approval approval) {
        return new ApiResponse<>(View.of(service.submit(id, approval.terms(), approval.confirmed())));
    }

    @GetMapping("/{id}")
    @Operation(summary = "가상 주문 상태 및 누적 체결 조회", tags = "가상 주문")
    public ApiResponse<View> find(@PathVariable UUID id) {
        return new ApiResponse<>(View.of(service.find(id)));
    }

    @GetMapping("/{id}/events")
    @Operation(summary = "가상 주문별 접수·체결·취소·거부 이력 조회", tags = "가상 주문")
    public ApiResponse<List<StatusEvent>> events(@PathVariable UUID id) {
        return new ApiResponse<>(service.events(id));
    }

    @PostMapping("/{id}/cancel")
    @Operation(summary = "가상 주문 잔량 취소", tags = "가상 주문")
    public ApiResponse<View> cancel(@PathVariable UUID id) {
        return new ApiResponse<>(View.of(service.cancel(id)));
    }

    @ExceptionHandler({SecurityException.class, NoSuchElementException.class})
    ResponseEntity<ApiError> missing() {
        return error(404, "ORDER_NOT_FOUND", "해당 가상 주문을 찾을 수 없습니다.");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiError> invalid() {
        return error(400, "INVALID_ORDER", "주문 내용을 확인해 주세요.");
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<ApiError> conflict() {
        return error(409, "ORDER_CONFLICT", "현재 주문 조건과 처리 상태를 다시 확인해 주세요.");
    }

    @ExceptionHandler(OutcomeUnknown.class)
    ResponseEntity<ApiError> unavailable() {
        return error(503, "MOCK_UNAVAILABLE", "가상 주문 서버의 응답을 확인할 수 없습니다.");
    }

    private ResponseEntity<ApiError> error(int status, String code, String message) {
        return ResponseEntity.status(status).body(new ApiError(status, code, message));
    }
}
