package com.stock.api.market;

import com.stock.api.auth.AccountSession;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.market.WatchlistStore.WatchlistItem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import jakarta.validation.constraints.Positive;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("!demo & (google | (local & !prod))")
@RequestMapping("/api/watchlists")
class WatchlistController {
    private final WatchlistStore store;

    WatchlistController(WatchlistStore store) {
        this.store = store;
    }

    @GetMapping
    @Operation(summary = "내 관심종목 조회", tags = "관심종목",
            description = "최근 추가순으로 반환합니다. 비활성화된 종목은 active=false로 유지합니다.")
    ApiResponse<List<WatchlistItem>> list(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session) {
        return new ApiResponse<>(store.list(session.userId()));
    }

    @PutMapping("/{stockId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "내 관심종목에 추가", tags = "관심종목",
            description = "종목 검색 결과의 id를 사용합니다. 이미 등록된 종목은 추가 시각을 유지합니다.",
            parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    void add(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
             @PathVariable @Positive long stockId) {
        if (!store.add(session.userId(), stockId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    @DeleteMapping("/{stockId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "내 관심종목에서 삭제", tags = "관심종목",
            description = "이미 삭제했거나 등록한 적 없는 종목도 204를 반환합니다.",
            parameters = @Parameter(name = "X-CSRF-TOKEN", in = ParameterIn.HEADER, required = true))
    void remove(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
                @PathVariable @Positive long stockId) {
        store.remove(session.userId(), stockId);
    }
}
