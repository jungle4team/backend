package com.stock.api.auth;

import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisAuthenticatedClient;
import com.stock.api.kis.KisReadRequest;
import com.stock.api.kis.KisSettlementCalendar;
import com.stock.api.order.execution.OrderSettlement.Ledger;
import com.stock.api.order.execution.OrderSettlement.SettlementReport;
import com.stock.api.order.port.OrderGateway.Side;
import com.stock.api.order.port.OrderGateway.State;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Read-only, including when live order dispatch is disabled. No browser-provided KIS identifiers. */
@RestController
@Profile("local & !prod & !demo & !mock-orders")
final class LiveSettlementController {
    private final JdbcTemplate db;
    private final KisAuthenticatedClient reads;
    private final KisAccountResolver accounts;

    LiveSettlementController(JdbcTemplate db, KisAuthenticatedClient reads, KisAccountResolver accounts) {
        this.db = db;
        this.reads = reads;
        this.accounts = accounts;
    }

    @GetMapping("/api/accounts/{accountId}/live-orders/{id}/settlement")
    @Operation(summary = "실전 주문 체결과 한투 수수료·세금·매매손익 대조", tags = "주문",
            description = "같은 날 같은 종목 매수·매도 각 1건이면 양쪽 비용과 실현손익을 추가 대조합니다. 조회 시점 기준이며 결제 완료 여부는 제공되지 않습니다.")
    ApiResponse<SettlementReport> settlement(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,
                                   @PathVariable long accountId, @PathVariable UUID id) {
        long user = login.userId();
        if (!accounts.active(user, accountId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var ledgers = ledgers(db, user, accountId, id);
        var order = ledgers.stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var result = order.compare(LocalDate.now(ZoneId.of("Asia/Seoul")), ledgers.subList(1, ledgers.size()),
                () -> reads.executeRead(user, accountId, new KisReadRequest.DailyOrders(order.day())),
                () -> reads.executeRead(user, accountId, new KisReadRequest.TradeProfit(order.day(), order.symbol())),
                () -> settlementDay(user, accountId, order.day()));
        if (!accounts.active(user, accountId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return new ApiResponse<>(result);
    }

    // One consistent snapshot. Two other filled orders already preclude unique attribution.
    static List<Ledger> ledgers(JdbcTemplate db, long user, long accountId, UUID id) {
        return db.query("""
                SELECT o.id, o.trading_day, o.symbol, o.side, o.state, o.action_kind, o.broker_branch,
                       o.broker_order_no, parent.broker_order_no AS original, o.quantity,
                       o.venue, (SELECT e.filled_amount_krw FROM live_executions e
                                  WHERE e.order_id=o.id AND e.filled>0 AND e.alert_kind='FILL'
                                  ORDER BY e.sequence_no DESC LIMIT 1) AS confirmed_amount,
                       (SELECT CASE WHEN e.state=o.state AND e.remaining=0
                                         AND e.filled+e.canceled+e.rejected=o.quantity THEN e.filled END
                          FROM live_executions e WHERE e.order_id=o.id ORDER BY e.sequence_no DESC LIMIT 1) AS filled,
                       (SELECT CASE WHEN sum(n.quantity)=o.quantity THEN sum(n.quantity::numeric*n.price) END
                          FROM live_execution_notices n WHERE n.order_id=o.id AND n.event_type='FILL') AS notice_amount
                FROM live_orders target
                JOIN live_orders o ON o.account_id=target.account_id AND o.user_id=target.user_id
                    AND o.trading_day=target.trading_day AND o.symbol=target.symbol
                LEFT JOIN live_orders parent ON parent.id=o.original_id
                WHERE target.user_id=? AND target.account_id=? AND target.id=?
                    AND (o.id=target.id OR (o.action_kind<>'CANCEL' AND EXISTS
                        (SELECT 1 FROM live_executions x WHERE x.order_id=o.id AND x.filled>0)))
                ORDER BY (o.id=target.id) DESC LIMIT 3
                """, (r, i) -> new Ledger(r.getObject("id",UUID.class), r.getObject("trading_day", LocalDate.class), r.getString("symbol"),
                Side.valueOf(r.getString("side")), State.valueOf(r.getString("state")),
                "CANCEL".equals(r.getString("action_kind")), r.getString("broker_branch"),
                r.getString("broker_order_no"), r.getString("original"), r.getLong("quantity"),
                r.getObject("filled", Long.class), r.getBigDecimal("notice_amount"), r.getString("venue"),
                r.getBigDecimal("confirmed_amount")), user, accountId, id);
    }

    private LocalDate settlementDay(long user, long account, LocalDate day) {
        try {
            return KisSettlementCalendar.secondDay(day,
                    reads.executeRead(user, account, KisSettlementCalendar.request(day)));
        } catch (ResponseStatusException unavailable) {
            if (!unavailable.getStatusCode().is5xxServerError()) throw unavailable;
            return null;
        }
    }
}
