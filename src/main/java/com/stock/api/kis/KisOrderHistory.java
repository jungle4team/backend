package com.stock.api.kis;

import static com.stock.api.kis.KisGateway.*;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.UUID;

import com.stock.api.order.execution.VerifiedCancellations;
import com.stock.api.order.execution.KisExecutions;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** 국내주식 주문 단위 조회. 주문시각과 누적 체결 수량을 구분한다. */
public record KisOrderHistory(LocalDate date, Instant fetchedAt, List<Entry> orders) {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss")
            .withResolverStyle(ResolverStyle.STRICT);

    public enum OrderVenue { KRX, NXT, SOR }
    public enum Side { BUY, SELL }
    public enum OrderRole { ORIGINAL, AMEND_OR_CANCEL }
    public enum Status { PENDING, PARTIALLY_FILLED, FILLED, CANCELLED, REJECTED, UNKNOWN }
    public record Entry(String orderNo, String originalOrderNo,
                        @Schema(description = "원주문(ORIGINAL) 또는 원주문을 참조하는 정정·취소 요청(AMEND_OR_CANCEL)")
                        OrderRole orderRole, OffsetDateTime orderedAt,
                        String symbol, @Schema(description = "주문 거래소. 미제공 또는 미확인 시 null") OrderVenue venue,
                        @Schema(description = "종목명. 미제공 시 null") String name, Side side,
                        @Schema(description = "주문구분명. 미제공 시 null") String orderType, Status status,
                        BigDecimal orderPriceKrw, long quantity, long filledQuantity, long remainingQuantity,
                        long cancelledQuantity, long rejectedQuantity, BigDecimal filledAmountKrw,
                        @Schema(description = "주문단가 × 미체결 잔량(원). 잔량이 있으나 단가가 없으면 null")
                        BigDecimal unfilledAmountKrw,
                        @JsonIgnore @Schema(hidden = true) String branch,
                        @JsonIgnore @Schema(hidden = true) String division,
                        UUID orderId, UUID clientOrderId,
                        @Schema(description = "당일 원주문의 취소 검토 후보. 실제 권한과 잔량은 주문 단계에서 재검사")
                        boolean cancelable) {
        public boolean receiptCandidate() {
            return venue != null && branch != null && orderNo.matches("[0-9]{10}") && !orderNo.equals("0000000000")
                    && originalOrderNo == null && remainingQuantity > 0
                    && rejectedQuantity == 0 && filledQuantity == quantity - remainingQuantity - cancelledQuantity
                    && (("00".equals(division) && orderPriceKrw.signum() > 0)
                        || ("01".equals(division) && orderPriceKrw.signum() == 0));
        }

        public Entry linked(UUID order, UUID client, boolean canCancel) {
            return new Entry(orderNo, originalOrderNo, orderRole, orderedAt, symbol, venue, name, side,
                    orderType, status, orderPriceKrw, quantity, filledQuantity, remainingQuantity,
                    cancelledQuantity, rejectedQuantity, filledAmountKrw, unfilledAmountKrw,
                    branch, division, order, client, canCancel);
        }
    }

    static Entry parse(JsonNode row, LocalDate date, VerifiedCancellations cancellations) {
        if (!date.format(DateTimeFormatter.BASIC_ISO_DATE).equals(required(row, "ord_dt"))) throw invalid();
        var side = switch (required(row, "sll_buy_dvsn_cd")) {
            case "01" -> Side.SELL;
            case "02" -> Side.BUY;
            default -> throw invalid();
        };
        String original = row.path("orgn_odno").asString("").strip();
        if (original.matches("0*")) original = null;
        long quantity = count(row, "ord_qty");
        long filled = count(row, "tot_ccld_qty");
        long remaining = count(row, "rmn_qty");
        KisExecutions.Cancellation cancellation;
        try {
            cancellation = cancellations.forRow(row);
        } catch (IllegalArgumentException badRow) {
            throw invalid();
        }
        long cancelled = cancellation.quantity();
        long rejected = count(row, "rjct_qty");
        if (quantity == 0 || filled > quantity || remaining > quantity - filled
                || cancelled > quantity || rejected > quantity) throw invalid();
        boolean isCancelled = cancellation.flagged();
        var price = money(row, "ord_unpr");
        var filledAmount = money(row, "tot_ccld_amt");
        var venue = venue(row);
        var division = label(row, "ord_dvsn_cd");
        if (!isCancelled && rejected != quantity - filled - remaining) {
            // History only. forRow already validated the cancellation count and any legacy alias.
            boolean unresolved = filled == 0 && remaining == 0 && rejected == 0 && cancelled == 0
                    && filledAmount.signum() == 0 && row.path("cncl_yn").asString().isBlank()
                    && venue != null && ("00".equals(division) || ("01".equals(division) && price.signum() == 0));
            if (!unresolved) throw invalid();
        }
        Status status;
        if (filled == quantity) status = Status.FILLED;
        else if (remaining > 0) status = filled > 0 ? Status.PARTIALLY_FILLED : Status.PENDING;
        else if (isCancelled || cancelled > 0) status = Status.CANCELLED;
        else if (rejected > 0) status = Status.REJECTED;
        else status = Status.UNKNOWN;

        try {
            var time = LocalTime.parse(required(row, "ord_tmd"), TIME);
            var unfilled = remaining > 0 && price.signum() == 0 ? null : price.multiply(BigDecimal.valueOf(remaining));
            return new Entry(required(row, "odno"), original,
                    original == null ? OrderRole.ORIGINAL : OrderRole.AMEND_OR_CANCEL,
                    date.atTime(time).atZone(SEOUL).toOffsetDateTime(), required(row, "pdno"),
                    venue, label(row, "prdt_name"), side, label(row, "ord_dvsn_name"), status,
                    price, quantity, filled, remaining, cancelled, rejected,
                    filledAmount, unfilled, branch(row), division, null, null, false);
        } catch (DateTimeException e) {
            throw invalid();
        }
    }

    private static String branch(JsonNode row) {
        String branch = label(row, "ord_gno_brno");
        return branch != null && branch.matches("[0-9]{5}") && !branch.equals("00000") ? branch : null;
    }

    private static OrderVenue venue(JsonNode row) {
        return switch (label(row, "excg_id_dvsn_cd")) {
            case "KRX" -> OrderVenue.KRX;
            case "NXT" -> OrderVenue.NXT;
            case "SOR" -> OrderVenue.SOR;
            case null, default -> null;
        };
    }

    private static String label(JsonNode row, String field) {
        var value = row.path(field);
        if (!value.isString()) return null;
        String text = value.asString().strip();
        return text.isEmpty() ? null : text;
    }

    private static BigDecimal money(JsonNode row, String field) {
        var value = decimal(row, field);
        if (value.signum() < 0) throw invalid();
        return value;
    }

    private static long count(JsonNode row, String field) {
        try {
            return money(row, field).longValueExact();
        } catch (ArithmeticException e) {
            throw invalid();
        }
    }
}
