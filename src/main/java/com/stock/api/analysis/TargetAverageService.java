package com.stock.api.analysis;

import com.stock.api.account.BalanceService;
import com.stock.api.kis.KisProfiles;
import com.stock.api.market.model.StockSymbol;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile(KisProfiles.ACCOUNT)
class TargetAverageService {
    enum Status { POSSIBLE, ALREADY_MET, UNREACHABLE, PRICE_UNAVAILABLE }
    enum PriceSource { USER_INPUT, BALANCE }

    record TargetAverageResponse(
            Long accountId, String environment, Instant fetchedAt, String symbol,
            long currentQuantity, BigDecimal currentAveragePriceKrw, BigDecimal targetAveragePriceKrw,
            @Schema(nullable = true, description = "사용자가 입력한 단가 또는 잔고 현재가. 현재가 미확인 시 null")
            BigDecimal assumedPriceKrw, PriceSource priceSource,
            @Schema(description = "수수료·세금 제외 가정으로 항상 false") boolean costsIncluded,
            @Schema(description = "POSSIBLE 추가 매수로 달성 가능, ALREADY_MET 이미 달성, UNREACHABLE 단가상 불가능, PRICE_UNAVAILABLE 현재가 미확인")
            Status status,
            @Schema(nullable = true, description = "목표 이하가 되는 최소 추가 주수. 이미 달성 시 0, 계산 불가 시 null")
            BigInteger requiredQuantity,
            @Schema(nullable = true, description = "비용을 제외한 추가 매수 대금(원)") BigDecimal requiredAmountKrw,
            @Schema(nullable = true, description = "추가 매수 후 평단(원), 소수 8자리까지 반올림")
            BigDecimal projectedAveragePriceKrw) {}

    private final BalanceService balances;

    TargetAverageService(BalanceService balances) {
        this.balances = balances;
    }

    TargetAverageResponse get(long userId, long accountId, String symbol, String target, String assumed) {
        if (accountId <= 0 || !StockSymbol.valid(symbol)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var targetPrice = price(target, true);
        var assumedPrice = assumed == null ? null : price(assumed, false);
        return calculate(AccountSnapshot.from(balances.get(userId, accountId)), symbol, targetPrice, assumedPrice);
    }

    // 평단은 잔고 단가와 동일한 소수 8자리까지 허용하고, 매수가는 정수 원으로 받는다.
    private static BigDecimal price(String value, boolean average) {
        if (!value.matches(average ? "[0-9]{1,16}(?:\\.[0-9]{1,8})?" : "[0-9]{1,16}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var price = new BigDecimal(value);
        if (price.signum() <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return price;
    }

    static TargetAverageResponse calculate(AccountSnapshot snapshot, String symbol, BigDecimal target,
                                             BigDecimal assumed) {
        var holding = snapshot.positions().get(symbol);
        if (holding == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var average = holding.averagePriceKrw();
        if (holding.quantity() <= 0 || average == null || average.signum() <= 0)
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        var price = assumed;
        if (price == null && holding.quote() != null) price = holding.quote().currentPriceKrw();
        if (price != null && price.signum() <= 0) price = null;

        Status status;
        BigInteger required = null;
        BigDecimal amount = null;
        BigDecimal projected = null;
        if (average.compareTo(target) <= 0) {
            status = Status.ALREADY_MET;
            required = BigInteger.ZERO;
            amount = BigDecimal.ZERO;
            projected = average;
        } else if (price == null) {
            status = Status.PRICE_UNAVAILABLE;
        } else if (price.compareTo(target) >= 0) {
            status = Status.UNREACHABLE;
        } else {
            status = Status.POSSIBLE;
            var quantity = BigDecimal.valueOf(holding.quantity());
            // n × (목표 - 매수가) >= 기존 수량 × (현재 평단 - 목표). 표시용 반올림은 마지막에만 한다.
            var additional = quantity.multiply(average.subtract(target))
                    .divide(target.subtract(price), 0, RoundingMode.CEILING);
            required = additional.toBigIntegerExact();
            amount = price.multiply(additional);
            projected = average.multiply(quantity).add(amount)
                    .divide(quantity.add(additional), 8, RoundingMode.HALF_UP).stripTrailingZeros();
        }
        return new TargetAverageResponse(snapshot.accountId(), snapshot.environment(), snapshot.fetchedAt(), symbol,
                holding.quantity(), average, target, price, assumed == null ? PriceSource.BALANCE : PriceSource.USER_INPUT,
                false, status, required, amount, projected);
    }
}
