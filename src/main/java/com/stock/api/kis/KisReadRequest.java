package com.stock.api.kis;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 허용된 읽기 작업만 추가한다. 호출자는 호스트, URL, 거래 ID, 인증 헤더를 지정할 수 없다. */
public sealed interface KisReadRequest<T> {
    T execute(KisReadSession session);

    record Balance() implements KisReadRequest<KisBalanceClient.Balance> {
        @Override public KisBalanceClient.Balance execute(KisReadSession session) {
            return session.balance();
        }
    }

    private static void requireSymbol(String symbol) {
        if (symbol == null || !symbol.matches("[0-9]{6}")) {
            throw new IllegalArgumentException("국내주식 종목 코드를 확인하세요.");
        }
    }

    record BuyingPower(String symbol, BigDecimal buyableAmountKrw, long buyableQuantity) {}
    record SellingPower(String symbol, long sellableQuantity) {}

    /** 미수 없는 국내주식 매수 여력. 단가를 생략하면 시장가 기준으로 조회한다. */
    record BuyableAmount(String symbol, Long limitPriceKrw) implements KisReadRequest<BuyingPower> {
        public BuyableAmount(String symbol) {
            this(symbol, null);
        }

        public BuyableAmount {
            requireSymbol(symbol);
            if (limitPriceKrw != null && limitPriceKrw <= 0) {
                throw new IllegalArgumentException("지정가는 양수여야 합니다.");
            }
        }

        @Override public BuyingPower execute(KisReadSession session) {
            return session.buyableAmount(symbol, limitPriceKrw);
        }
    }

    record SellableQuantity(String symbol) implements KisReadRequest<SellingPower> {
        public SellableQuantity {
            requireSymbol(symbol);
        }

        @Override public SellingPower execute(KisReadSession session) {
            return session.sellableQuantity(symbol);
        }
    }

    enum Market { KRX, NXT, INTEGRATED }
    record Price(Market market, String symbol, BigDecimal currentPriceKrw) {}

    record CurrentPrice(Market market, String symbol) implements KisReadRequest<Price> {
        public CurrentPrice {
            requireSymbol(symbol);
            if (market == null) throw new IllegalArgumentException("시장을 확인하세요.");
        }

        @Override public Price execute(KisReadSession session) {
            return session.currentPrice(market, symbol);
        }
    }

    /** 원 단위 시세와 주 단위 누적 거래량. 52주 대비율은 한투의 부호 있는 백분율이다. */
    record Quote(Market market, String symbol, LocalDate tradingDay,
                 long currentPriceKrw, long openKrw, long highKrw, long lowKrw, long volume,
                 Long week52High, LocalDate week52HighDate, BigDecimal changeFrom52WeekHighPct,
                 Long week52Low, LocalDate week52LowDate, BigDecimal changeFrom52WeekLowPct) {}

    record DetailedQuote(Market market, String symbol) implements KisReadRequest<Quote> {
        public DetailedQuote {
            requireSymbol(symbol);
            if (market == null) throw new IllegalArgumentException("시장을 확인하세요.");
        }

        @Override public Quote execute(KisReadSession session) {
            return session.detailedQuote(market, symbol);
        }
    }
}
