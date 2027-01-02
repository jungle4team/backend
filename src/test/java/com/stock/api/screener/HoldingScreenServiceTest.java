package com.stock.api.screener;

import static com.stock.api.screener.HoldingScreenService.*;
import static org.junit.jupiter.api.Assertions.*;

import com.stock.api.analysis.AccountSnapshot;
import com.stock.api.analysis.AccountSnapshot.Quote;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.util.LinkedMultiValueMap;
import tools.jackson.databind.json.JsonMapper;

class HoldingScreenServiceTest {
    private static final AccountSnapshot SAMPLE = new JsonMapper().readValue(
            HoldingScreenServiceTest.class.getResourceAsStream("/analysis/sample-account.json"), AccountSnapshot.class);

    private static HoldingFilters filters(String... pairs) {
        var params = new LinkedMultiValueMap<String, String>();
        for (int i = 0; i < pairs.length; i += 2) params.add(pairs[i], pairs[i + 1]);
        return HoldingFilters.parse(params);
    }

    private static Quote sampleQuote(String symbol) {
        return SAMPLE.positions().get(symbol).quote();
    }

    @Test void combinesAllFiltersOnTheSameQuoteAndKeepsTheOriginalAccount() {
        var conditions = filters("marketCapKrw", "gte:100000000000000", "tradingValueKrw", "gt:30000000000",
                "dayChangePct", "gte:-1.20", "dayChangePct", "lt:0");
        var result = evaluate(SAMPLE, conditions, HoldingScreenServiceTest::sampleQuote);
        assertEquals(5, result.scannedCount());
        assertEquals(1, result.matches().size());
        var row = result.matches().getFirst();
        assertEquals("005930", row.symbol());
        assertEquals(50, row.quantity());
        assertEquals(new BigDecimal("-1.2"), row.dayChangePct());
        assertEquals(BigDecimal.valueOf(460_000_000_000_000L), row.marketCapKrw());
        assertEquals(BigDecimal.valueOf(32_000_000_000L), row.tradingValueKrw());
        assertEquals(SAMPLE.fetchedAt(), row.quoteAsOf());
        assertEquals(SAMPLE.fetchedAt(), result.lastQuoteFetchedAt());
        assertTrue(result.unavailable().isEmpty());
        assertNull(result.nextAfterSymbol());
        assertEquals(5, SAMPLE.positions().size());
        assertEquals(BigDecimal.valueOf(3_000_000), SAMPLE.depositKrw());
    }

    @ParameterizedTest
    @CsvSource({"lt:0,2", "lte:0,3", "eq:0.00,1", "gte:0,3", "gt:0,2", "gt:3,0"})
    void changeOnlyDoesNotRequestMarketDataEvenWhenNoRowsMatch(String condition, int expected) {
        var result = evaluate(SAMPLE, filters("dayChangePct", condition), symbol -> fail());
        assertEquals(QuoteSource.BALANCE, result.quoteSource());
        assertEquals(expected, result.matches().size());
        assertEquals(SAMPLE.fetchedAt(), result.lastQuoteFetchedAt());
        assertEquals(5, result.totalHoldings());
        assertNull(result.nextAfterSymbol());
    }

    @Test void exactBoundsUseTheReportedValuesWithoutRounding() {
        var result = evaluate(SAMPLE, filters("marketCapKrw", "lte:150000000000000",
                        "marketCapKrw", "gte:150000000000000", "tradingValueKrw", "eq:30000000000"),
                HoldingScreenServiceTest::sampleQuote);
        assertEquals(List.of("000660"), result.matches().stream().map(ScreenedHolding::symbol).toList());
    }

    @Test void doesNotSubstituteTheBalanceForMissingKrxValuesOrConfuseUnknownWithZero() {
        var result = evaluate(SAMPLE, filters("dayChangePct", "gt:0", "tradingValueKrw", "eq:0"), symbol -> {
            if (symbol.equals("000660")) return null;
            var quote = sampleQuote(symbol);
            return new Quote(quote.currentPriceKrw(), quote.dayChangePct(), null, null, null, quote.fetchedAt());
        });
        assertTrue(result.matches().isEmpty());
        assertEquals(List.of("000660", "035420"), result.unavailable().stream().map(UnavailableHolding::symbol).toList());
        assertEquals(List.of("dayChangePct", "tradingValueKrw"), result.unavailable().getFirst().missingFields());
        assertEquals(List.of("tradingValueKrw"), result.unavailable().getLast().missingFields());
    }

    @Test void cursorAdvancesByScannedSymbolsEvenWithNoMatchesAndNoExtraLookup() {
        var positions = new HashMap<String, AccountSnapshot.Position>();
        for (int i = 11; i > 0; i--) positions.put("0000%02d".formatted(i), SAMPLE.positions().get("005930"));
        var account = new AccountSnapshot(null, "SAMPLE", SAMPLE.fetchedAt(), null, null, null, null, null, positions);
        var lookups = new ArrayList<String>();
        var first = evaluate(account, filters("tradingValueKrw", "lt:1"), symbol -> {
            lookups.add(symbol);
            return sampleQuote("005930");
        });
        assertEquals(10, lookups.size());
        assertEquals("000010", first.nextAfterSymbol());
        assertTrue(first.matches().isEmpty());
        var last = evaluate(account, filters("tradingValueKrw", "lt:1", "afterSymbol", first.nextAfterSymbol()), symbol -> {
            lookups.add(symbol);
            return sampleQuote("005930");
        });
        assertEquals(1, last.scannedCount());
        assertNull(last.nextAfterSymbol());
        assertEquals(positions.keySet().stream().sorted().toList(), lookups);
    }
}
