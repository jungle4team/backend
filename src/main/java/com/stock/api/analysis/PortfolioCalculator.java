package com.stock.api.analysis;

import com.stock.api.analysis.PortfolioService.PurchaseChange;
import com.stock.api.analysis.PortfolioService.PurchaseScenario;
import com.stock.api.market.StockCatalog.Sector;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import static java.math.BigDecimal.ZERO;

/** 같은 잔고와 분류표를 고정해 각 가정을 독립적으로 계산한다. */
final class PortfolioCalculator {
    private static final String UNKNOWN = "UNCLASSIFIED";
    enum CashBasis { D2_ESTIMATED_DEPOSIT, CASH }
    enum Status {
        OK, NON_POSITIVE_ASSETS, VALUATION_UNAVAILABLE, HOLDINGS_MISMATCH,
        NOT_HELD, PRICE_UNAVAILABLE, PRICE_MISMATCH, QUANTITY_OVERFLOW, INSUFFICIENT_CASH
    }

    record PortfolioResponse(Long accountId, String environment,
            @Schema(description = "원본 잔고 조회 완료 시각") Instant fetchedAt,
            CashBasis cashBasis, boolean costsIncluded, @Schema(nullable = true) BigDecimal sectorLimitPct,
            Status status, PortfolioWeights before, List<PurchaseResult> scenarios) {}
    record PortfolioWeights(BigDecimal totalAssetsKrw, BigDecimal holdingsValueKrw,
            BigDecimal cashKrw, @Schema(nullable = true) BigDecimal cashWeightPct,
            @Schema(nullable = true) BigDecimal cashWeightChangePp,
            @Schema(description = "총평가액에서 주식 평가액과 기준 현금을 뺀 차액. 현금에 합산하지 않음")
            BigDecimal unreconciledAmountKrw,
            List<PositionWeight> positions, List<SectorWeight> sectors) {}
    record PositionWeight(String symbol, String name, long quantity, BigDecimal currentPriceKrw,
            @Schema(nullable = true, description = "시세 기준 시각. 잔고에서 제공하지 않으면 null") Instant quoteAsOf,
            String sectorCode, @Schema(nullable = true) LocalDate sectorAsOf,
            @Schema(nullable = true) Boolean sectorNeedsReview, BigDecimal evaluationAmountKrw,
            @Schema(nullable = true) BigDecimal weightPct, @Schema(nullable = true) BigDecimal weightChangePp) {}
    record SectorWeight(String sectorCode, String sectorName, BigDecimal evaluationAmountKrw,
            @Schema(nullable = true) BigDecimal weightPct, @Schema(nullable = true) BigDecimal weightChangePp,
            @Schema(nullable = true, description = "반올림 전 상한 초과 여부. 미분류·상한 미설정·계산 불가 시 null")
            Boolean exceedsLimit) {}
    record PurchaseResult(List<PurchaseChange> changes, Status status,
            @Schema(nullable = true, description = "계산 실패 원인이 된 종목") String problemSymbol,
            @Schema(nullable = true) BigDecimal purchaseAmountKrw,
            @Schema(description = "추가 매수 후 구성. 해당 가정을 계산할 수 없으면 null")
            PortfolioWeights after) {}

    private final AccountSnapshot snapshot;
    private final Map<String, Sector> sectors;
    private final BigDecimal limit;
    private final CashBasis cashBasis;
    private final BigDecimal cash;
    private final Status status;

    PortfolioCalculator(AccountSnapshot snapshot, Map<String, Sector> sectors, BigDecimal limit) {
        this.snapshot = snapshot;
        this.sectors = Map.copyOf(sectors);
        this.limit = limit;
        cashBasis = "REAL".equals(snapshot.environment()) ? CashBasis.D2_ESTIMATED_DEPOSIT : CashBasis.CASH;
        cash = cashBasis == CashBasis.CASH ? snapshot.depositKrw() : snapshot.d2EstimatedDepositKrw();
        status = checkBalance();
    }

    PortfolioResponse calculate(List<PurchaseScenario> scenarios) {
        var before = weights(Map.of(), ZERO);
        return new PortfolioResponse(snapshot.accountId(), snapshot.environment(), snapshot.fetchedAt(),
                cashBasis, false, limit, status, before, scenarios.stream().map(this::simulate).toList());
    }

    private Status checkBalance() {
        if (cash == null || snapshot.totalAssetsKrw() == null || snapshot.holdingsValueKrw() == null)
            return Status.VALUATION_UNAVAILABLE;
        var sum = ZERO;
        for (var holding : snapshot.positions().values()) {
            var amount = holding.evaluationAmountKrw();
            if (amount == null || amount.signum() < 0) return Status.VALUATION_UNAVAILABLE;
            sum = sum.add(amount);
        }
        if (sum.compareTo(snapshot.holdingsValueKrw()) != 0) return Status.HOLDINGS_MISMATCH;
        return snapshot.totalAssetsKrw().signum() > 0 ? Status.OK : Status.NON_POSITIVE_ASSETS;
    }

    private PurchaseResult simulate(PurchaseScenario scenario) {
        var changes = scenario.changes();
        if (status != Status.OK) return new PurchaseResult(changes, status, null, null, null);
        var added = new HashMap<String, Long>();
        var cost = ZERO;
        for (var change : changes) {
            var symbol = change.symbol();
            var position = snapshot.positions().get(symbol);
            if (position == null) return new PurchaseResult(changes, Status.NOT_HELD, symbol, null, null);
            long delta = change.delta().longValueExact();
            if (delta == 0) continue;
            if (delta > Long.MAX_VALUE - position.quantity())
                return new PurchaseResult(changes, Status.QUANTITY_OVERFLOW, symbol, null, null);
            var quote = position.quote();
            if (quote == null || quote.currentPriceKrw() == null || quote.currentPriceKrw().signum() <= 0)
                return new PurchaseResult(changes, Status.PRICE_UNAVAILABLE, symbol, null, null);
            var price = quote.currentPriceKrw();
            if (price.multiply(BigDecimal.valueOf(position.quantity())).compareTo(position.evaluationAmountKrw()) != 0)
                return new PurchaseResult(changes, Status.PRICE_MISMATCH, symbol, null, null);
            added.put(symbol, delta);
            cost = cost.add(price.multiply(change.delta()));
        }
        var budget = snapshot.virtualAvailableCashKrw() == null ? cash : snapshot.virtualAvailableCashKrw();
        if (cost.signum() > 0 && cost.compareTo(budget) > 0)
            return new PurchaseResult(changes, Status.INSUFFICIENT_CASH, null, cost, null);
        return new PurchaseResult(changes, Status.OK, null, cost, weights(added, cost));
    }

    private PortfolioWeights weights(Map<String, Long> added, BigDecimal cost) {
        var positions = new ArrayList<PositionWeight>();
        var groups = new TreeMap<String, SectorAmounts>();
        for (var entry : snapshot.positions().entrySet()) {
            var symbol = entry.getKey();
            var holding = entry.getValue();
            var quote = holding.quote();
            var price = quote == null ? null : quote.currentPriceKrw();
            long delta = added.getOrDefault(symbol, 0L);
            var increase = delta == 0 ? ZERO : price.multiply(BigDecimal.valueOf(delta));
            var amount = plus(holding.evaluationAmountKrw(), increase);
            var sector = sectors.get(symbol);
            var code = sector == null ? Objects.requireNonNullElse(holding.sectorCode(), UNKNOWN) : sector.code();
            var name = sector == null ? (UNKNOWN.equals(code) ? "미분류" : code) : sector.name();
            positions.add(new PositionWeight(symbol, holding.name(), holding.quantity() + delta, price,
                    quote == null ? null : quote.asOf(), code, sector == null ? null : sector.asOf(),
                    sector == null ? null : sector.needsReview(), amount, percent(amount), percent(increase)));
            groups.computeIfAbsent(code, key -> new SectorAmounts(name)).add(amount, increase);
        }
        positions.sort(Comparator.comparing(PositionWeight::symbol));
        var bySector = new ArrayList<SectorWeight>();
        groups.forEach((code, group) -> {
            Boolean exceeded = status != Status.OK || limit == null || UNKNOWN.equals(code) ? null
                    : group.value.movePointRight(2).compareTo(snapshot.totalAssetsKrw().multiply(limit)) > 0;
            bySector.add(new SectorWeight(code, group.name, group.value, percent(group.value),
                    percent(group.increase), exceeded));
        });
        var holdings = plus(snapshot.holdingsValueKrw(), cost);
        var remaining = plus(cash, cost.negate());
        var total = snapshot.totalAssetsKrw();
        var difference = total == null || holdings == null || remaining == null ? null
                : total.subtract(holdings).subtract(remaining);
        return new PortfolioWeights(total, holdings, remaining, percent(remaining), percent(cost.negate()),
                difference, List.copyOf(positions), List.copyOf(bySector));
    }

    private BigDecimal percent(BigDecimal amount) {
        return status == Status.OK ? amount.movePointRight(2).divide(snapshot.totalAssetsKrw(), 2, RoundingMode.HALF_UP)
                : null;
    }

    private static BigDecimal plus(BigDecimal amount, BigDecimal change) {
        return amount == null ? null : amount.add(change);
    }

    // 금액으로 합산한 뒤 한 번만 반올림한다. 미확인 종목이 있으면 해당 업종 합계도 미확인이다.
    private static final class SectorAmounts {
        final String name;
        BigDecimal value = ZERO;
        BigDecimal increase = ZERO;

        SectorAmounts(String name) { this.name = name; }

        void add(BigDecimal amount, BigDecimal change) {
            value = amount == null ? null : plus(value, amount);
            increase = increase.add(change);
        }
    }
}
