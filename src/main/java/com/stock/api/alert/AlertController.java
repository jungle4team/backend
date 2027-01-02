package com.stock.api.alert;

import com.stock.api.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.alert.AlertRoom.*;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@org.springframework.context.annotation.Profile("!prod")
@RestController
@RequestMapping("/api")
public class AlertController {
    private final Optional<AlertAccess> access;
    private final AlertRooms rooms;

    public AlertController(Optional<AlertAccess> access, AlertRooms rooms) {
        this.access = access;
        this.rooms = rooms;
    }

    private AlertRoom current() {
        return rooms.forUser(access.orElseThrow(() -> new ResponseStatusException(UNAUTHORIZED)).currentUserId());
    }

    @PostMapping("/price-alerts")
    @Operation(summary = "종목별 가격·하락률 조건과 선택한 녹화 가상 지정가 예약 저장", tags = "알림")
    public ApiResponse<AlertView> save(@RequestBody Rule rule) {
        return new ApiResponse<>(current().save(rule));
    }

    @GetMapping("/price-alerts")
    @Operation(summary = "내 감시 조건과 예약 상태 조회", tags = "알림")
    public ApiResponse<List<AlertView>> list() {
        return new ApiResponse<>(current().list());
    }

    @PostMapping("/price-alerts/{id}/{action}")
    @Operation(summary = "발동 전 감시 정지·재개·취소", tags = "알림")
    public ApiResponse<AlertView> change(@PathVariable("id") UUID id, @PathVariable("action") Action action) {
        return new ApiResponse<>(current().change(id, action));
    }

    @GetMapping("/notifications")
    @Operation(summary = "가격·체결·거부 알림함 조회", tags = "알림")
    public ApiResponse<List<Notice>> inbox() {
        return new ApiResponse<>(current().inbox());
    }

    @PostMapping("/notifications/{id}/read")
    @Operation(summary = "내 알림 읽음 처리", tags = "알림")
    public ApiResponse<Notice> read(@PathVariable("id") UUID id) {
        return new ApiResponse<>(current().markRead(id));
    }
}
