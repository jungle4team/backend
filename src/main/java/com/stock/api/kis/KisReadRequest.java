package com.stock.api.kis;

import com.stock.api.market.quote.KisQuotes.Endpoint;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/** 허용된 읽기 작업만 추가한다. 호출자는 호스트, URL, 거래 ID, 인증 헤더를 지정할 수 없다. */
public sealed interface KisReadRequest<T> {
    T execute(KisReadSession session);

    sealed interface MarketRead<T> extends KisReadRequest<T> {
        T read(KisGateway gateway, KisGateway.Keys keys, KisGateway.Token token);
        @Override default T execute(KisReadSession session) {
            throw new UnsupportedOperationException("Quote requests require a server grant");
        }
    }

    record QuotePage(Endpoint endpoint, Map<String, String> query) implements MarketRead<JsonNode> {
        public QuotePage { query = Map.copyOf(query); }

        @Override public JsonNode read(KisGateway gateway, KisGateway.Keys keys, KisGateway.Token token) {
            var page = gateway.quote(keys, token, this);
            // An incomplete VI page cannot establish which event was last.
            if (endpoint == Endpoint.VI && !Set.of("", "D", "E").contains(page.continuation()))
                throw KisGateway.invalid();
            return page.body();
        }
    }

    record Balance() implements KisReadRequest<KisBalanceClient.Balance> {
        @Override public KisBalanceClient.Balance execute(KisReadSession session) {
            return session.balance();
        }
    }

    // 토큰 재발급이나 연속 조회 도중 자정이 지나도 같은 영업일 범위로 조회한다.
    final class TodayOrders implements KisReadRequest<KisOrderHistory> {
        private final LocalDate date = LocalDate.now(KisOrderHistory.SEOUL);

        @Override public KisOrderHistory execute(KisReadSession session) {
            return session.dailyOrders(date);
        }
    }

    record SettlementDay(LocalDate day) implements KisReadRequest<LocalDate> {
        public SettlementDay { requireDay(day); }

        @Override public LocalDate execute(KisReadSession session) {
            return session.settlementDay(day);
        }
    }

    record DailyOrders(LocalDate day) implements KisReadRequest<KisOrderHistory> {
        public DailyOrders { requireDay(day); }

        @Override public KisOrderHistory execute(KisReadSession session) {
            return session.dailyOrders(day);
        }
    }

    /** Capture the Seoul cutover once, including when a token refresh restarts the read. */
    final class TradingPeriod {
        final LocalDate from, to, recentFrom;
        final String symbol;

        public TradingPeriod(LocalDate from, LocalDate to, String symbol) {
            var today = LocalDate.now(KisOrderHistory.SEOUL);
            if (from == null || to == null || from.getYear() < 1000 || from.isAfter(to) || to.isAfter(today)
                    || ChronoUnit.DAYS.between(from, to) >= 366) {
                throw new IllegalArgumentException("조회 기간을 확인하세요.");
            }
            if (symbol != null) requireSymbol(symbol);
            this.from = from;
            this.to = to;
            this.symbol = symbol == null ? "" : symbol;
            this.recentFrom = today.minusMonths(3);
        }
    }

    record PeriodOrders(TradingPeriod period) implements KisReadRequest<List<KisOrderHistory.Entry>> {
        @Override public List<KisOrderHistory.Entry> execute(KisReadSession session) {
            return session.periodOrders(period);
        }
    }

    record PeriodProfits(TradingPeriod period) implements KisReadRequest<KisPeriodProfit> {
        @Override public KisPeriodProfit execute(KisReadSession session) {
            return session.periodProfits(period);
        }
    }

    record TradeProfit(LocalDate day, String symbol) implements KisReadRequest<KisTradeProfit> {
        public TradeProfit {
            requireDay(day);
            requireSymbol(symbol);
        }

        @Override public KisTradeProfit execute(KisReadSession session) {
            return session.tradeProfit(day, symbol);
        }
    }

    private static void requireDay(LocalDate day) {
        if (day == null || day.getYear() < 1000 || day.isAfter(LocalDate.now(KisOrderHistory.SEOUL))) {
            throw new IllegalArgumentException("매매일자를 확인하세요.");
        }
    }

    /** Internal reconciliation keeps the branch, padded cursors and the broker continuation header. */
    record ExecutionPage(LocalDate day, String fk, String nk, boolean next)
            implements KisReadRequest<KisGateway.Page> {
        @Override public KisGateway.Page execute(KisReadSession session) {
            return session.executionPage(day, fk, nk, next);
        }

        @Override public String toString() { return "ExecutionPage[redacted]"; }
    }

    private static void requireSymbol(String symbol) {
        if (symbol == null || !symbol.matches("[0-9A-Z]{6}")) {
            throw new IllegalArgumentException("국내주식 종목 코드를 확인하세요.");
        }
    }

    record LimitReference(long limitPriceKrw, BigDecimal buyableAmountKrw, long buyableQuantity) {}
    record BuyingPower(String symbol, BigDecimal buyableAmountKrw, long buyableQuantity,
                       LimitReference limitReference) {}
    record SellingPower(String symbol, long sellableQuantity) {}

    /** 미수 없는 시장가 매수 여력. 지정가 결과는 전량 매수 한도로 사용할 수 없는 참고값이다. */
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

    record CashQuote(BigDecimal noCreditAmount, long quantity, BigDecimal cash, long unitPrice) {}
    record CashQuotes(CashQuote market, CashQuote limit) {}

    record ManualCashQuotes(String symbol, long price) implements KisReadRequest<CashQuotes> {
        public ManualCashQuotes {
            requireSymbol(symbol);
            if (price <= 1) throw new IllegalArgumentException("Invalid limit price");
        }

        @Override public CashQuotes execute(KisReadSession session) {
            return new CashQuotes(session.cashQuote(symbol, null), session.cashQuote(symbol, price));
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

    record CurrentPrice(Market market, String symbol) implements MarketRead<Price> {
        public CurrentPrice {
            requireSymbol(symbol);
            if (market == null) throw new IllegalArgumentException("시장을 확인하세요.");
        }

        @Override public Price read(KisGateway gateway, KisGateway.Keys keys, KisGateway.Token token) {
            return KisReadSession.currentPrice(gateway.currentPrice(keys, token, market, symbol), market, symbol);
        }
    }

    /** 원 단위 시세와 주 단위 누적 거래량. 52주 대비율은 한투의 부호 있는 백분율이다. */
    record Quote(Market market, String symbol, LocalDate tradingDay,
                 long currentPriceKrw, long openKrw, long highKrw, long lowKrw, long volume,
                 Long week52High, LocalDate week52HighDate, BigDecimal changeFrom52WeekHighPct,
                 Long week52Low, LocalDate week52LowDate, BigDecimal changeFrom52WeekLowPct) {}

    record DetailedQuote(Market market, String symbol) implements MarketRead<Quote> {
        public DetailedQuote {
            requireSymbol(symbol);
            if (market == null) throw new IllegalArgumentException("시장을 확인하세요.");
        }

        @Override public Quote read(KisGateway gateway, KisGateway.Keys keys, KisGateway.Token token) {
            return KisReadSession.detailedQuote(gateway.currentPrice(keys, token, market, symbol), market, symbol);
        }
    }
}
