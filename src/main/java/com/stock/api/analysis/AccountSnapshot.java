package com.stock.api.analysis;

import com.stock.api.account.BalanceService.BalanceResponse;
import com.stock.api.order.port.VirtualBalanceReader;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** 한 번 읽은 잔고와 종목별 시세. 분석 중 재조회하거나 주문 상태를 변경하지 않는다. */
public record AccountSnapshot(Long accountId, String environment, Instant fetchedAt,
                              BigDecimal totalAssetsKrw, BigDecimal holdingsValueKrw,
                              BigDecimal depositKrw, BigDecimal d2EstimatedDepositKrw,
                              BigDecimal virtualAvailableCashKrw, Map<String, Position> positions) {
    public AccountSnapshot {
        positions = Map.copyOf(positions);
    }

    public record Position(String name, long quantity, BigDecimal averagePriceKrw,
                           BigDecimal evaluationAmountKrw, String sectorCode, Quote quote) {}

    /** asOf는 시장 기준 시각, fetchedAt은 조회 완료 시각. 원천에 없는 값은 null로 둔다. */
    public record Quote(BigDecimal currentPriceKrw, BigDecimal dayChangePct,
                        BigDecimal marketCapKrw, BigDecimal tradingValueKrw,
                        Instant asOf, Instant fetchedAt) {}

    public static AccountSnapshot from(BalanceResponse balance) {
        var positions = balance.holdings().stream().collect(Collectors.toMap(h -> h.symbol(),
                h -> new Position(h.name(), h.quantity(), h.averagePriceKrw(), h.evaluationAmountKrw(), null,
                        new Quote(h.currentPriceKrw(), h.dayChangePct(), null, null, null, balance.fetchedAt()))));
        return new AccountSnapshot(balance.accountId(), balance.environment(), balance.fetchedAt(), balance.totalAssetsKrw(),
                balance.holdingsValueKrw(), balance.depositKrw(), balance.d2EstimatedDepositKrw(), null, positions);
    }

    /** 가상 잔고에는 예약분도 포함한다. 같은 시점의 가격이 하나라도 없으면 전체 평가액은 미확인이다. */
    public static AccountSnapshot fromVirtual(VirtualBalanceReader.Balance balance, Instant at,
                                              Map<String, Quote> quotes) {
        Objects.requireNonNull(at);
        var positions = new HashMap<String, Position>();
        var cash = BigDecimal.valueOf(balance.cash());
        var holdings = BigDecimal.ZERO;
        for (var entry : balance.positions().entrySet()) {
            var position = entry.getValue();
            if (position.quantity() == 0) continue;
            var quote = quotes.get(entry.getKey());
            if (quote != null && !at.equals(quote.asOf())) quote = null;
            var price = quote == null ? null : quote.currentPriceKrw();
            var value = price == null || price.signum() <= 0 ? null
                    : price.multiply(BigDecimal.valueOf(position.quantity()));
            holdings = value == null || holdings == null ? null : holdings.add(value);
            positions.put(entry.getKey(), new Position(null, position.quantity(), position.averagePrice(),
                    value, null, quote));
        }
        return new AccountSnapshot(null, "VIRTUAL", at, holdings == null ? null : cash.add(holdings),
                holdings, cash, null, BigDecimal.valueOf(balance.availableCash()), positions);
    }
}
