package com.stock.api.analysis;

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
class PerformanceReportController {
    private final PerformanceReportService reports;

    PerformanceReportController(PerformanceReportService reports) {
        this.reports = reports;
    }

    @GetMapping("/api/accounts/{accountId}/performance-reports")
    @Operation(summary = "계좌 기간 성과 리포트", tags = "계좌",
            description = "한국 날짜 양끝 포함 최대 366일. 연결일 전 거래는 계좌별 과거 거래 동의 범위에서만 조회합니다. "
                    + "매매·잔고·입출금, 회원 매수 한도와 계좌별 손실 한도를 조회합니다. "
                    + "매도분 원가 기준 실현 수익률과 계좌 전체 수익률을 구분하며 미확인 값은 null과 사유를 반환합니다.")
    ApiResponse<PerformanceReportService.PerformanceReport> report(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @PathVariable long accountId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return new ApiResponse<>(reports.read(session.userId(), accountId, from, to));
    }
}
