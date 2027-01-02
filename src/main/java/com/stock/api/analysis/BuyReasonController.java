package com.stock.api.analysis;

import com.stock.api.analysis.BuyReasonService.*;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.order.application.PurchaseReader.Buyer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

abstract class BuyReasonController {
    record CreateBuyReason(@NotNull UUID orderId, String goal, List<String> tags, @Size(max = 300) String text) {}
    record UpdateBuyReason(@NotNull @Positive Long expectedVersion, String goal,
                           List<String> tags, @Size(max = 300) String text) {}

    private final BuyReasonService reasons;

    BuyReasonController(BuyReasonService reasons) {
        this.reasons = reasons;
    }

    @GetMapping("/purchases")
    @Operation(summary = "종목별 체결 매수 목록과 매수 이유 작성 여부")
    public ApiResponse<List<PurchaseItem>> purchases(
            @Parameter(hidden = true) @ModelAttribute(name = "buyer", binding = false) Buyer buyer,
            @RequestParam String symbol, @RequestParam(defaultValue = "20") int limit) {
        return new ApiResponse<>(reasons.list(buyer, symbol, limit));
    }

    @GetMapping("/purchases/{orderId}")
    @Operation(summary = "매수 원주문과 최신 매수 이유 조회")
    public ApiResponse<PurchaseDetail> purchase(
            @Parameter(hidden = true) @ModelAttribute(name = "buyer", binding = false) Buyer buyer,
            @PathVariable UUID orderId) {
        return new ApiResponse<>(reasons.detail(buyer, orderId));
    }

    @PostMapping("/buy-reasons")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "체결된 매수에 이유 작성", description = "태그나 직접 입력한 본문 중 하나 이상이 필요합니다.")
    public ApiResponse<BuyReason> createBuyReason(
            @Parameter(hidden = true) @ModelAttribute(name = "buyer", binding = false) Buyer buyer,
            @Valid @RequestBody CreateBuyReason request) {
        return new ApiResponse<>(reasons.create(buyer, request.orderId(),
                new Content(request.goal(), request.tags(), request.text())));
    }

    @PutMapping("/buy-reasons/{reasonId}")
    @Operation(summary = "매수 이유 전체 수정", description = "내용이 바뀐 경우에만 새 버전을 저장합니다.")
    public ApiResponse<BuyReason> updateBuyReason(
            @Parameter(hidden = true) @ModelAttribute(name = "buyer", binding = false) Buyer buyer,
            @PathVariable UUID reasonId, @Valid @RequestBody UpdateBuyReason request) {
        return new ApiResponse<>(reasons.replace(buyer, reasonId, request.expectedVersion(),
                new Content(request.goal(), request.tags(), request.text())));
    }

    @GetMapping("/buy-reasons/{reasonId}/versions")
    @Operation(summary = "최초 작성본을 포함해 최신순으로 매수 이유 10개씩 조회")
    public ApiResponse<VersionPage> buyReasonVersions(
            @Parameter(hidden = true) @ModelAttribute(name = "buyer", binding = false) Buyer buyer,
            @PathVariable UUID reasonId,
            @Parameter(description = "첫 요청은 생략합니다. 다음 요청에는 응답의 nextBeforeVersion을 지정합니다.")
            @RequestParam(required = false) Long beforeVersion) {
        return new ApiResponse<>(reasons.versions(buyer, reasonId, beforeVersion));
    }

    @DeleteMapping("/buy-reasons/{reasonId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "매수 이유와 해당 기록의 모든 수정 이력 삭제")
    public void deleteBuyReason(
            @Parameter(hidden = true) @ModelAttribute(name = "buyer", binding = false) Buyer buyer,
            @PathVariable UUID reasonId, @RequestParam long expectedVersion) {
        reasons.delete(buyer, reasonId, expectedVersion);
    }
}
