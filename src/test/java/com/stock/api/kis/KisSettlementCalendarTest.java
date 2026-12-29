package com.stock.api.kis;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class KisSettlementCalendarTest {
    private final LocalDate day = LocalDate.of(2026,12,24);
    private final String response = """
            {"output":[{"bass_dt":"20261224","sttl_day_yn":"Y"},
             {"bass_dt":"20261225","sttl_day_yn":"N"},
             {"bass_dt":"20261227","sttl_day_yn":"N"},
             {"bass_dt":"20261226","sttl_day_yn":"N"},
             {"bass_dt":"20261228","sttl_day_yn":"Y"},
             {"bass_dt":"20261229","sttl_day_yn":"Y"}]}
            """;
    private LocalDate result(String body) {
        return KisSettlementCalendar.secondDay(day, new ObjectMapper().readTree(body));
    }
    @Test void skipsHolidaysAndWeekendsWithoutCountingTradeDay() {
        assertEquals("20261224", KisSettlementCalendar.request(day).query().get("BASS_DT"));
        assertEquals(LocalDate.of(2026,12,29),result(response));
    }
    @Test void neverExtrapolatesMissingOrContradictoryDays() {
        assertNull(result(response.replace("20261227","20261230")));
        assertNull(result(response.replace("20261229","20261225")));
        assertNull(result(response.replace("sttl_day_yn","opnd_yn")));
        assertNull(result(response.replace("20261228","not-a-day")));
    }
}
