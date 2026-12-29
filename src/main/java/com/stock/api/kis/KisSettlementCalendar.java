package com.stock.api.kis;

import com.stock.api.market.quote.KisQuotes.Endpoint;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** CTCA0903R settlement days are not necessarily exchange opening days. */
public final class KisSettlementCalendar {
    private KisSettlementCalendar() {}

    public static KisReadRequest.QuotePage request(LocalDate tradingDay) {
        return new KisReadRequest.QuotePage(Endpoint.HOLIDAY, Map.of(
                "BASS_DT", tradingDay.format(DateTimeFormatter.BASIC_ISO_DATE),
                "CTX_AREA_FK", "", "CTX_AREA_NK", ""));
    }

    public static LocalDate secondDay(LocalDate tradingDay, JsonNode response) {
        if (response == null || !response.path("output").isArray()) return null;
        var days = new HashMap<LocalDate,String>();
        for (var row : response.path("output")) {
            if (row.isObject() && row.isEmpty()) continue;
            LocalDate date;
            try {
                date = LocalDate.parse(row.path("bass_dt").asString(""), DateTimeFormatter.BASIC_ISO_DATE);
            } catch (DateTimeParseException malformed) {
                return null;
            }
            if (!date.isAfter(tradingDay)) continue;
            String flag = row.path("sttl_day_yn").asString("");
            var old = days.putIfAbsent(date, flag);
            if (old != null && !old.equals(flag)) return null;
        }
        int count = 0;
        for (var day = tradingDay.plusDays(1); days.containsKey(day); day = day.plusDays(1)) {
            String flag = days.get(day);
            if ("N".equals(flag)) continue;
            if (!"Y".equals(flag)) return null;
            if (++count == 2) return day;
        }
        return null;
    }
}
