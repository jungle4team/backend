package com.stock.api.order.guard;

/** Stable, public validation detail. Never exposes broker messages or grants a retry. */
public final class OrderBlock extends IllegalStateException {
    public enum Reason {
        ROUTE_UNAVAILABLE("거래소와 주문 유형 또는 원주문을 확인하세요."),
        SYMBOL_NOT_ALLOWED("주문이 허용된 종목을 확인하세요."),
        INVALID_TICK("지정가가 호가 단위에 맞지 않아요."),
        QUANTITY_LIMIT("종목별 주문 수량 한도를 확인하세요."),
        PRICE_RANGE("지정가가 가격 범위를 벗어났어요."),
        BUY_LIMIT("매수 한도를 확인하세요."),
        INSUFFICIENT_BUYING_POWER("현재 지정가의 매수 가능 금액과 수량을 확인하세요."),
        INSUFFICIENT_SELLABLE("매도 가능 수량과 기존 미체결 주문을 확인하세요."),
        CAPACITY_STALE("주문 가능 수량 조회의 유효 시간이 지났어요."),
        RISK_UNCONFIRMED("종목별 VI·거래정지·가격 제한 정보를 확인하지 못했어요."),
        RISK_STALE("종목별 VI·거래정지 확인 시간이 지났어요."),
        TRADING_HALTED("거래정지 상태인 종목이에요."),
        VI_ACTIVE("변동성 완화장치(VI)가 발동된 종목이에요."),
        MARKET_UNAVAILABLE("장 상태 또는 시세 유효 시간을 확인하세요."),
        CANCEL_SESSION_UNAVAILABLE("취소 가능 시간과 최신 장 상태를 확인할 수 없어요."),
        CHANGE_CAPACITY_UNAVAILABLE("한투에서 원주문의 정정·취소 가능 수량을 확인할 수 없어요. 주문 내역을 확인하세요."),
        REVIEW_MISMATCH("검토한 주문과 확인 내용이 달라요."),
        DRAFT_EXPIRED("주문 초안의 거래일 또는 유효 시간을 확인하세요."),
        ORDER_STATE_CHANGED("주문 상태가 바뀌었어요. 재전송하지 말고 내역을 확인하세요.");

        private final String message;
        Reason(String message) { this.message = message; }
        public String message() { return message; }
    }

    private final Reason reason;
    public OrderBlock(Reason reason) { this(reason, reason.name()); }
    OrderBlock(Reason reason, String detail) { super(detail); this.reason = reason; }
    public Reason reason() { return reason; }
}
