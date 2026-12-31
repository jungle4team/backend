package com.stock.api.analysis;

import static com.stock.api.analysis.TargetAverageService.*;
import static org.junit.jupiter.api.Assertions.*;

import com.stock.api.analysis.AccountSnapshot.Position;
import com.stock.api.order.port.OrderGateway.VirtualAccount;
import com.stock.api.order.port.VirtualBalanceReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class TargetAverageServiceTest {
    private static final AccountSnapshot SAMPLE = new JsonMapper().readValue(
            TargetAverageServiceTest.class.getResourceAsStream("/analysis/sample-account.json"), AccountSnapshot.class);
    private static final String SYMBOL = "005380";

    @Test void sampleReconcilesAtOneTimeAndHasNoLiveAccount() {
        assertEquals("SAMPLE", SAMPLE.environment());
        assertNull(SAMPLE.accountId());
        var total = BigDecimal.ZERO;
        var semiconductor = BigDecimal.ZERO;
        for (var holding : SAMPLE.positions().values()) {
            assertEquals(SAMPLE.fetchedAt(), holding.quote().asOf());
            assertEquals(holding.evaluationAmountKrw(),
                    holding.quote().currentPriceKrw().multiply(BigDecimal.valueOf(holding.quantity())));
            total = total.add(holding.evaluationAmountKrw());
            if ("SEMICONDUCTOR".equals(holding.sectorCode()))
                semiconductor = semiconductor.add(holding.evaluationAmountKrw());
        }
        assertEquals(50, SAMPLE.positions().get("005930").quantity());
        assertEquals(BigDecimal.valueOf(78000), SAMPLE.positions().get("005930").quote().currentPriceKrw());
        assertEquals(BigDecimal.valueOf(8_000_000), semiconductor);
        assertEquals(BigDecimal.valueOf(17_000_000), total);
        assertEquals(total, SAMPLE.holdingsValueKrw());
        assertEquals(BigDecimal.valueOf(20_000_000), total.add(SAMPLE.depositKrw()));
        assertEquals(BigDecimal.valueOf(20_000_000), SAMPLE.totalAssetsKrw());
        assertThrows(UnsupportedOperationException.class, () -> SAMPLE.positions().clear());
    }

    @Test void virtualInputPreservesReservationsAndNeverUsesOutOfTimeQuotes() {
        var account = new VirtualAccount(UUID.randomUUID());
        var position = new VirtualBalanceReader.Position(10, 2, BigDecimal.valueOf(100000));
        var balance = new VirtualBalanceReader.Balance(account, 3_000_000, 300_000, Map.of(SYMBOL, position));
        var quotes = Map.of(SYMBOL, SAMPLE.positions().get(SYMBOL).quote());
        var snapshot = AccountSnapshot.fromVirtual(balance, SAMPLE.fetchedAt(), quotes);
        assertNull(snapshot.accountId());
        assertEquals("VIRTUAL", snapshot.environment());
        assertEquals(BigDecimal.valueOf(3_800_000), snapshot.totalAssetsKrw());
        assertEquals(BigInteger.TEN, calculate(snapshot, SYMBOL, BigDecimal.valueOf(90000), null).requiredQuantity());
        assertEquals(2_700_000, balance.availableCash());
        assertEquals(8, balance.position(SYMBOL).sellableQuantity());

        var stale = AccountSnapshot.fromVirtual(balance, SAMPLE.fetchedAt().plusSeconds(1), quotes);
        assertNull(stale.totalAssetsKrw());
        assertNull(stale.holdingsValueKrw());
        assertEquals(Status.PRICE_UNAVAILABLE, calculate(stale, SYMBOL, BigDecimal.valueOf(90000), null).status());
        assertEquals(Status.ALREADY_MET, calculate(stale, SYMBOL, BigDecimal.valueOf(100000), null).status());
        assertEquals(BigInteger.TEN, calculate(stale, SYMBOL, BigDecimal.valueOf(90000),
                BigDecimal.valueOf(80000)).requiredQuantity());
    }

    @Test void tenMoreSharesReachTheTargetAndNineDoNot() {
        var result = calculate(SAMPLE, SYMBOL, BigDecimal.valueOf(90000), null);
        assertEquals(Status.POSSIBLE, result.status());
        assertEquals(PriceSource.BALANCE, result.priceSource());
        assertEquals(BigInteger.TEN, result.requiredQuantity());
        assertEquals(BigDecimal.valueOf(800000), result.requiredAmountKrw());
        assertEquals(0, BigDecimal.valueOf(90000).compareTo(result.projectedAveragePriceKrw()));
        assertFalse(result.costsIncluded());
        assertMinimal(result);
        assertEquals(10, SAMPLE.positions().get(SYMBOL).quantity());
        assertEquals(BigDecimal.valueOf(3_000_000), SAMPLE.depositKrw());
    }

    @Test void fractionalBoundaryUsesExactProductsBeforeDisplayRounding() {
        var result = calculate(SAMPLE, SYMBOL, new BigDecimal("89999.99999999"), BigDecimal.valueOf(80000));
        assertEquals(BigInteger.valueOf(11), result.requiredQuantity());
        assertEquals(BigDecimal.valueOf(880000), result.requiredAmountKrw());
        assertEquals(new BigDecimal("89523.80952381"), result.projectedAveragePriceKrw());
        assertMinimal(result);
    }

    @Test void veryLargeShareCountsAndAmountsDoNotOverflow() {
        var holding = SAMPLE.positions().get(SYMBOL);
        var large = new Position(holding.name(), Long.MAX_VALUE, holding.averagePriceKrw(),
                null, null, holding.quote());
        var snapshot = new AccountSnapshot(null, "SAMPLE", SAMPLE.fetchedAt(), null, null,
                null, null, null, Map.of(SYMBOL, large));
        var result = calculate(snapshot, SYMBOL, new BigDecimal("80000.00000001"), null);
        assertTrue(result.requiredQuantity().compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
        assertMinimal(result);
    }

    // 양변에 총 주수를 곱해 계산값과 한 주 적은 경우를 각각 검산한다.
    private static void assertMinimal(TargetAverageResponse result) {
        var n = new BigDecimal(result.requiredQuantity());
        var count = BigDecimal.valueOf(result.currentQuantity());
        var old = count.multiply(result.currentAveragePriceKrw());
        var paid = old.add(result.requiredAmountKrw());
        var max = count.add(n).multiply(result.targetAveragePriceKrw());
        assertEquals(0, n.multiply(result.assumedPriceKrw()).compareTo(result.requiredAmountKrw()));
        assertTrue(paid.compareTo(max) <= 0);
        assertTrue(paid.subtract(result.assumedPriceKrw()).compareTo(max.subtract(result.targetAveragePriceKrw())) > 0);
    }

    @ParameterizedTest @ValueSource(longs = {100000, 110000})
    void meetingTheTargetAlreadyNeedsNoPurchase(long target) {
        var result = calculate(SAMPLE, SYMBOL, BigDecimal.valueOf(target), BigDecimal.valueOf(120000));
        assertEquals(Status.ALREADY_MET, result.status());
        assertEquals(BigInteger.ZERO, result.requiredQuantity());
        assertEquals(BigDecimal.ZERO, result.requiredAmountKrw());
        assertEquals(result.currentAveragePriceKrw(), result.projectedAveragePriceKrw());
    }

    @ParameterizedTest @ValueSource(longs = {80000, 85000, 120000})
    void cannotReachTheTargetAtOrAboveThatPrice(long price) {
        var result = calculate(SAMPLE, SYMBOL, BigDecimal.valueOf(80000), BigDecimal.valueOf(price));
        assertEquals(Status.UNREACHABLE, result.status());
        assertNull(result.requiredQuantity());
        assertNull(result.requiredAmountKrw());
        assertNull(result.projectedAveragePriceKrw());
    }
}
