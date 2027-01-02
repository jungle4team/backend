package com.stock.api.analysis;

import static com.stock.api.analysis.PortfolioCalculator.*;
import static com.stock.api.analysis.PortfolioService.*;
import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

import com.stock.api.analysis.AccountSnapshot.Position;
import com.stock.api.analysis.AccountSnapshot.Quote;
import com.stock.api.order.port.OrderGateway.VirtualAccount;
import com.stock.api.order.port.VirtualBalanceReader;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class PortfolioCalculatorTest {
    private static final AccountSnapshot SAMPLE = new JsonMapper().readValue(
            PortfolioCalculatorTest.class.getResourceAsStream("/analysis/sample-account.json"), AccountSnapshot.class);
    private static final String SAMSUNG = "005930";

    private static PurchaseScenario buy(long delta) {
        return new PurchaseScenario(List.of(new PurchaseChange(SAMSUNG, valueOf(delta))));
    }

    private static SectorWeight chips(PortfolioWeights result) {
        return result.sectors().stream().filter(s -> "SEMICONDUCTOR".equals(s.sectorCode())).findFirst().orElseThrow();
    }

    private static PositionWeight samsung(PortfolioWeights result) {
        return result.positions().stream().filter(p -> SAMSUNG.equals(p.symbol())).findFirst().orElseThrow();
    }

    @Test void comparesBothPurchasesAgainstTheOriginalSampleWithoutChangingIt() {
        var calculator = new PortfolioCalculator(SAMPLE, Map.of(), valueOf(45));
        var result = calculator.calculate(List.of(buy(20), buy(10), buy(0)));
        var before = result.before();
        assertEquals(Status.OK, result.status());
        assertEquals(SAMPLE.fetchedAt(), result.fetchedAt());
        assertFalse(result.costsIncluded());
        assertEquals("19.50", samsung(before).weightPct().toPlainString());
        assertEquals("40.00", chips(before).weightPct().toPlainString());
        assertEquals("15.00", before.cashWeightPct().toPlainString());
        assertFalse(chips(before).exceedsLimit());
        var twenty = result.scenarios().get(0);
        assertEquals(Status.OK, twenty.status());
        assertEquals(valueOf(1_560_000), twenty.purchaseAmountKrw());
        assertEquals(valueOf(1_440_000), twenty.after().cashKrw());
        assertEquals("7.20", twenty.after().cashWeightPct().toPlainString());
        assertEquals("-7.80", twenty.after().cashWeightChangePp().toPlainString());
        assertEquals(70, samsung(twenty.after()).quantity());
        assertEquals("27.30", samsung(twenty.after()).weightPct().toPlainString());
        assertEquals("7.80", samsung(twenty.after()).weightChangePp().toPlainString());
        assertEquals(valueOf(9_560_000), chips(twenty.after()).evaluationAmountKrw());
        assertEquals("47.80", chips(twenty.after()).weightPct().toPlainString());
        assertEquals("7.80", chips(twenty.after()).weightChangePp().toPlainString());
        assertTrue(chips(twenty.after()).exceedsLimit());
        var ten = result.scenarios().get(1).after();
        assertEquals(60, samsung(ten).quantity());
        assertEquals(valueOf(2_220_000), ten.cashKrw());
        assertEquals("11.10", ten.cashWeightPct().toPlainString());
        assertEquals("23.40", samsung(ten).weightPct().toPlainString());
        assertEquals(valueOf(8_780_000), chips(ten).evaluationAmountKrw());
        assertEquals("43.90", chips(ten).weightPct().toPlainString());
        assertFalse(chips(ten).exceedsLimit());
        for (var scenario : result.scenarios()) {
            var after = scenario.after();
            assertEquals(valueOf(20_000_000), after.totalAssetsKrw());
            assertEquals(after.totalAssetsKrw(), after.holdingsValueKrw().add(after.cashKrw()));
            assertEquals(after.holdingsValueKrw(), after.sectors().stream()
                    .map(SectorWeight::evaluationAmountKrw).reduce(ZERO, BigDecimal::add));
        }
        assertEquals(before, result.scenarios().get(2).after());
        assertEquals(before, calculator.calculate(List.of()).before());
        assertEquals(50, SAMPLE.positions().get(SAMSUNG).quantity());
        assertEquals(valueOf(3_000_000), SAMPLE.depositKrw());
    }

    @Test void combinesMultipleStocksAndRejectsAnEntireScenarioIfItsCashRunsOut() {
        var actions = List.of(new PurchaseChange(SAMSUNG, valueOf(20)), new PurchaseChange("000660", valueOf(7)));
        var tooMuch = new PurchaseScenario(List.of(actions.getFirst(), new PurchaseChange("000660", valueOf(8))));
        var result = new PortfolioCalculator(SAMPLE, Map.of(), null)
                .calculate(List.of(tooMuch, new PurchaseScenario(actions), buy(Long.MAX_VALUE)));
        assertEquals(Status.INSUFFICIENT_CASH, result.scenarios().getFirst().status());
        assertNull(result.scenarios().getFirst().after());
        var after = result.scenarios().get(1).after();
        assertEquals(valueOf(5000), after.cashKrw());
        assertEquals(valueOf(10_995_000), chips(after).evaluationAmountKrw());
        assertNull(chips(after).exceedsLimit());
        assertEquals(Status.QUANTITY_OVERFLOW, result.scenarios().getLast().status());
    }

    @Test void comparesUnroundedAmountsAndTreatsEqualityAsWithinTheLimit() {
        var exact = new PortfolioCalculator(SAMPLE, Map.of(), valueOf(40)).calculate(List.of());
        assertFalse(chips(exact.before()).exceedsLimit());
        var almost = new AccountSnapshot(null, "SAMPLE", SAMPLE.fetchedAt(), valueOf(19_999_999),
                SAMPLE.holdingsValueKrw(), valueOf(2_999_999), null, null, SAMPLE.positions());
        var rounded = new PortfolioCalculator(almost, Map.of(), valueOf(40)).calculate(List.of());
        assertEquals("40.00", chips(rounded.before()).weightPct().toPlainString());
        assertTrue(chips(rounded.before()).exceedsLimit());
    }

    @Test void sectorWeightsUseTheSumOfAmountsInsteadOfRoundedPercentages() {
        var unit = new Position("종목", 1, ONE, ONE, "SEMICONDUCTOR", null);
        var snapshot = new AccountSnapshot(null, "SAMPLE", SAMPLE.fetchedAt(), valueOf(3), valueOf(2), ONE,
                null, null, Map.of("000660", unit, SAMSUNG, unit));
        var weights = new PortfolioCalculator(snapshot, Map.of(), null).calculate(List.of()).before();
        assertEquals("33.33", samsung(weights).weightPct().toPlainString());
        assertEquals("66.67", chips(weights).weightPct().toPlainString());
        assertEquals("33.33", weights.cashWeightPct().toPlainString());
    }

    @Test void cashOnlyAccountWithPositiveAssetsHasFullCashWeight() {
        var snapshot = new AccountSnapshot(1L, "REAL", SAMPLE.fetchedAt(), valueOf(50000),
                ZERO, valueOf(60000), valueOf(50000), null, Map.of());
        var result = new PortfolioCalculator(snapshot, Map.of(), null).calculate(List.of(buy(1)));
        assertEquals(Status.OK, result.status());
        assertEquals("100.00", result.before().cashWeightPct().toPlainString());
        assertTrue(result.before().sectors().isEmpty());
        assertEquals(Status.NOT_HELD, result.scenarios().getFirst().status());
    }

    @Test void reservedCashAndSharesStayInAssetsButCannotFundThePurchaseTwice() {
        var balance = new VirtualBalanceReader.Balance(new VirtualAccount(UUID.randomUUID()), 200000, 122000,
                Map.of(SAMSUNG, new VirtualBalanceReader.Position(10, 2, valueOf(80000))));
        var quotes = Map.of(SAMSUNG, SAMPLE.positions().get(SAMSUNG).quote());
        var snapshot = AccountSnapshot.fromVirtual(balance, SAMPLE.fetchedAt(), quotes);
        var result = new PortfolioCalculator(snapshot, Map.of(), valueOf(10)).calculate(List.of(buy(1), buy(2)));
        assertEquals(valueOf(980000), result.before().totalAssetsKrw());
        assertEquals(10, samsung(result.before()).quantity());
        assertEquals(valueOf(122000), result.scenarios().getFirst().after().cashKrw());
        assertEquals(Status.INSUFFICIENT_CASH, result.scenarios().getLast().status());
        var unknown = result.before().sectors().getFirst();
        assertEquals("UNCLASSIFIED", unknown.sectorCode());
        assertEquals(valueOf(780000), unknown.evaluationAmountKrw());
        assertNull(unknown.exceedsLimit());
        var stale = AccountSnapshot.fromVirtual(balance, SAMPLE.fetchedAt().plusSeconds(1), quotes);
        var missing = new PortfolioCalculator(stale, Map.of(), null).calculate(List.of(buy(1)));
        assertEquals(Status.VALUATION_UNAVAILABLE, missing.status());
        assertNull(missing.before().cashWeightPct());
        assertNull(samsung(missing.before()).weightPct());
        assertNull(missing.before().sectors().getFirst().evaluationAmountKrw());
        assertNull(missing.scenarios().getFirst().after());
    }

    @Test void invalidTotalsOrPricesNeverGenerateMisleadingProjectedWeights() {
        assertEquals(Status.NON_POSITIVE_ASSETS, oneStock(0, 78000, 78000).status());
        assertEquals(Status.HOLDINGS_MISMATCH, oneStock(90000, 79000, 78000).status());
        assertEquals(Status.PRICE_UNAVAILABLE, oneStock(90000, 78000, 0).status());
        assertEquals(Status.PRICE_MISMATCH, oneStock(90000, 78000, 78001).status());
    }

    private static PurchaseResult oneStock(int total, int holdings, int price) {
        var quote = new Quote(valueOf(price), null, null, null, null, SAMPLE.fetchedAt());
        var holding = new Position("삼성전자", 1, valueOf(70000), valueOf(78000), null, quote);
        var snapshot = new AccountSnapshot(1L, "REAL", SAMPLE.fetchedAt(), valueOf(total),
                valueOf(holdings), valueOf(20000), valueOf(12000), null, Map.of(SAMSUNG, holding));
        var result = new PortfolioCalculator(snapshot, Map.of(), null).calculate(List.of(buy(1)));
        if (result.status() != Status.OK) assertNull(result.before().cashWeightPct());
        assertNull(result.scenarios().getFirst().after());
        return result.scenarios().getFirst();
    }
}
