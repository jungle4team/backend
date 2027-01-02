package com.stock.api.account;

import com.stock.api.auth.AccountSession;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.ACCOUNT)
class AssetChangeController {
    private final AssetChangeReader changes;

    AssetChangeController(AssetChangeReader changes) {
        this.changes = changes;
    }

    @GetMapping("/api/accounts/{accountId}/asset-changes")
    @Operation(summary = "전 거래일 대비 계좌 변동과 매매·입출금 내역", tags = "계좌",
            description = "한국 날짜 양끝 포함 최대 366일. 연결일 전 거래는 계좌별 과거 거래 동의 범위에서만 조회합니다. "
                    + "저장된 스냅샷만 거래일 오름차순으로 조회합니다. "
                    + "전일 자료 또는 입출금 근거가 부족한 항목은 null로 반환합니다.")
    ApiResponse<AssetChangeReader.AssetChanges> changes(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return new ApiResponse<>(changes.read(session.userId(), accountId, from, to));
    }
}
