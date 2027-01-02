package com.stock.api.briefing;

import com.stock.api.auth.AccountSession;
import com.stock.api.briefing.BriefingNewsService.BriefingDocument;
import com.stock.api.briefing.BriefingNewsService.BriefingFeed;
import com.stock.api.common.response.ApiError;
import com.stock.api.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("!demo & (google | (local & !prod))")
@RequestMapping("/api/briefing/news")
@io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "로그인 필요",
        content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
@io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "필수 동의 누락",
        content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
@io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "AI 문서 View 조회 실패",
        content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
class BriefingNewsController {
    private final BriefingNewsService news;

    BriefingNewsController(BriefingNewsService news) {
        this.news = news;
    }

    @GetMapping(produces = "application/json")
    @Operation(summary = "브리핑 뉴스·공시 목록", tags = "브리핑",
            description = "발표 날짜·시각·id 순입니다. 시각이 없는 문서는 같은 날짜의 끝에 둡니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "scope=보유에서 본인의 연결된 계좌가 아님",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503",
            description = "AI 문서 View, 보유 잔고 또는 관심종목 조회 실패",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 결과",
            useReturnTypeSchema = true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "잘못된 조건 또는 다른 조건에서 만든 커서",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    ApiResponse<BriefingFeed> list(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
            @Parameter(schema = @Schema(allowableValues = {"전체", "기사", "공시"}, defaultValue = "전체"))
            @RequestParam(value = "kind", defaultValue = "전체") String kind,
            @Parameter(description = "발표일 시작(포함)") @RequestParam(value = "from", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = "발표일 끝(포함)") @RequestParam(value = "to", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @Parameter(schema = @Schema(allowableValues = {"전체", "보유", "관심"}, defaultValue = "전체"))
            @RequestParam(value = "scope", defaultValue = "전체") String scope,
            @Parameter(description = "scope=보유일 때 필수. 본인의 연결된 계좌")
            @RequestParam(value = "accountId", required = false) Long accountId,
            @Parameter(description = "sectors의 업종 이름. 비우면 업종 전체")
            @RequestParam(value = "sector", required = false) String sector,
            @Parameter(schema = @Schema(allowableValues = {"desc", "asc"}, defaultValue = "desc"))
            @RequestParam(value = "sort", defaultValue = "desc") String sort,
            @Parameter(description = "1~50") @RequestParam(value = "limit", defaultValue = "15") int limit,
            @Parameter(description = "앞 응답의 nextCursor. 같은 조건으로 보냅니다.")
            @RequestParam(value = "cursor", required = false) String cursor) {
        return new ApiResponse<>(news.feed(session.userId(), kind, from, to, scope, accountId, sector, sort, limit,
                cursor));
    }

    @GetMapping(value = "/{id}", produces = "application/json")
    @Operation(summary = "브리핑 뉴스·공시 상세", tags = "브리핑",
            description = "본문 제공 범위를 정하기 전까지 access는 LINK_ONLY이고 text는 null입니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "문서",
            useReturnTypeSchema = true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "version 누락 또는 오류",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "없는 문서 또는 지난 버전",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    ApiResponse<BriefingDocument> detail(
            @Parameter(example = "PUBLISHER:102") @PathVariable("id") String id,
            @Parameter(description = "목록 항목의 version") @RequestParam("version") int version) {
        return new ApiResponse<>(news.document(id, version));
    }
}
