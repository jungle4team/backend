package com.stock.api.kis;

import java.time.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class KisMinuteRepairTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Clock clock = Clock.fixed(OPEN.plusSeconds(185), KST);
    private final LocalTime first = LocalTime.of(9, 0);

    private String row(String minute, int volume) {
        return """
                {"stck_bsop_date":"20261224","stck_cntg_hour":"09%s00","stck_oprc":"97",
                 "stck_hgpr":"101","stck_lwpr":"96","stck_prpr":"100","cntg_vol":"%d"}
                """.formatted(minute, volume);
    }

    private tools.jackson.databind.JsonNode page(long cumulative, String... rows) {
        return JSON.readTree("""
                {"rt_cd":"0","output1":{"acml_vol":"%d"},"output2":[%s]}
                """.formatted(cumulative, String.join(",", rows)));
    }

    @Test void paginatesBackwardsAndSubtractsOnlyTheOpenMinuteFromFirstSnapshot() {
        var calls = new AtomicInteger();
        var repair = new KisMinuteRepair(clock, (market, cursor) -> {
            assertEquals(SAMSUNG, market);
            if (calls.getAndIncrement() == 0) return page(111, row("03", 6), row("02", 2));
            assertEquals(first.plusMinutes(1), cursor);
            return page(115, row("01", 2), row("00", 1));
        });
        var result = repair.load(SAMSUNG, first, first.plusMinutes(2)).orElseThrow();
        assertEquals(105, result.cumulativeEnd());
        assertEquals(List.of(1L, 2L, 2L), result.rows().stream().map(r -> r.volume()).toList());
    }

    @Test void staleDuplicatedOrUnavailableResponsesCannotConfirm() {
        var stale = new KisMinuteRepair(clock, (m, t) -> page(50, row("00", 2)));
        assertTrue(stale.load(SAMSUNG, first, first).isEmpty());
        var duplicate = new KisMinuteRepair(clock, (m, t) -> page(50, row("01", 2), row("00", 2), row("00", 2)));
        assertTrue(duplicate.load(SAMSUNG, first, first).isEmpty());
        var failed = new KisMinuteRepair(clock, (m, t) -> { throw new java.io.IOException(); });
        assertTrue(failed.load(SAMSUNG, first, first).isEmpty());
    }
}
