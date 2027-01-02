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
@RequestMapping("/api/accounts/{accountId}/asset-snapshots")
class AssetSnapshotController {
    private final AssetSnapshotReader reader;

    AssetSnapshotController(AssetSnapshotReader reader) {
        this.reader = reader;
    }

    @GetMapping
    @Operation(summary = "장마감 계좌 요약 목록", tags = "계좌",
            description = "한국 날짜 양끝 포함 최대 366일. 오늘까지 저장된 날짜만 거래일 오름차순으로 반환합니다.")
    ApiResponse<AssetSnapshotReader.AssetSnapshotList> list(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return new ApiResponse<>(reader.list(session.userId(), accountId, from, to));
    }

    @GetMapping("/{tradingDate}")
    @Operation(summary = "거래일별 장마감 계좌 요약과 보유 종목", tags = "계좌",
            description = "한국 거래일 기준으로 저장된 값만 조회합니다. 보유 종목이 없으면 positions는 빈 배열입니다.")
    ApiResponse<AssetSnapshotReader.AssetSnapshotDetail> detail(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId,
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate tradingDate) {
        return new ApiResponse<>(reader.detail(session.userId(), accountId, tradingDate));
    }
}
