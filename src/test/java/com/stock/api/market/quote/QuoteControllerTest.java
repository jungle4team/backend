package com.stock.api.market.quote;

import com.stock.api.common.exception.ApiExceptionHandler;
import com.stock.api.market.quote.KisQuotes.Endpoint;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class QuoteControllerTest {
    private static final String ROOT = "/api/stocks/005930/";
    private static final String DAILY = "candles?period=DAILY&basis=ADJUSTED&from=2024-01-01&to=2024-04-11";
    private static final String PRICE = """
            {"rt_cd":"0","output":{"stck_shrn_iscd":"005930","stck_prpr":"123","stck_oprc":"120",
            "stck_hgpr":"124","stck_lwpr":"118","acml_vol":"3000000000"}}
            """;
    private static final String BAR = """
            {"stck_bsop_date":"20240102","stck_oprc":"110","stck_hgpr":"130",
             "stck_lwpr":"105","stck_clpr":"123","acml_vol":"12345"}
            """;
    private static final String EMPTY = "{\"rt_cd\":\"0\",\"output2\":[]}";
    private final ObjectMapper json = new ObjectMapper();
    private final ArrayDeque<String> replies = new ArrayDeque<>();
    private final List<Map<String, String>> queries = new ArrayList<>();
    private final List<Endpoint> endpoints = new ArrayList<>();
    private final MockMvc mvc = setup(Optional.of((symbol, venue) ->
            Optional.of(new KisQuotes((endpoint, query) -> {
            endpoints.add(endpoint);
            queries.add(query);
            if (replies.isEmpty()) throw new IllegalStateException("private details");
            return json.readTree(replies.remove());
        }, symbol, venue))));

    private static MockMvc setup(Optional<QuoteClientProvider> provider) {
        return MockMvcBuilders.standaloneSetup(new QuoteController(provider))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    private MockHttpServletRequestBuilder request(String path) {
        return get(ROOT + path).param("venue", "KRX").principal(() -> "viewer");
    }

    private String page(String... rows) {
        return "{\"rt_cd\":\"0\",\"output2\":[" + String.join(",", rows) + "]}";
    }

    @ParameterizedTest
    @CsvSource({"KRX,J", "NXT,NX", "INTEGRATED,UN"})
    void current(String venue, String code) throws Exception {
        replies.add(PRICE);
        mvc.perform(get(ROOT + "quotes").param("venue", venue).param("accountId", "ignored")
                        .principal(() -> "viewer"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.venue").value(venue))
                .andExpect(jsonPath("$.data.basis").value("ORIGINAL"))
                .andExpect(jsonPath("$.data.price").value(123))
                .andExpect(jsonPath("$.data.volume").value(3000000000L))
                .andExpect(jsonPath("$.data.week52High").doesNotExist())
                .andExpect(jsonPath("$.data.week52Low").doesNotExist())
                .andExpect(jsonPath("$.data.tradingDay").doesNotExist())
                .andExpect(jsonPath("$.data.fetchedAt").value(containsString("+09:00")));
        assertEquals(List.of(Endpoint.PRICE), endpoints);
        assertEquals(Map.of("FID_INPUT_ISCD", "005930", "FID_COND_MRKT_DIV_CODE", code), queries.getFirst());
    }

    @ParameterizedTest
    @CsvSource({"+3.45,3.45,00,NONE", "-4.13,-4.13,01,CAUTION", "0.00,0,02,WARNING",
                "0,0,03,RISK", "0,0,99,UNKNOWN"})
    void quoteIncludesSignedChangeSummaryAndRiskFlags(String input, double expected, String code,
            String warning) throws Exception {
        replies.add(PRICE.replace("}}", """
                ,"prdy_ctrt":"%s","hts_avls":"1234567","stck_mxpr":"150","stck_llam":"90",
                 "temp_stop_yn":"Y","mang_issu_cls_code":"N","mrkt_warn_cls_code":"%s",
                 "bstp_kor_isnm":" 전기전자 "}}
                """.formatted(input, code)));
        mvc.perform(request("quotes")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changePercent").value(expected))
                .andExpect(jsonPath("$.data.marketCapKrw").value(123456700000000L))
                .andExpect(jsonPath("$.data.upperLimitPrice").value(150))
                .andExpect(jsonPath("$.data.lowerLimitPrice").value(90))
                .andExpect(jsonPath("$.data.temporarilyHalted").value(true))
                .andExpect(jsonPath("$.data.managed").value(false))
                .andExpect(jsonPath("$.data.marketWarning").value(warning))
                .andExpect(jsonPath("$.data.industryName").value("전기전자"));
        assertEquals(List.of(Endpoint.PRICE), endpoints);
    }

    @Test void unavailableFieldsNeverBecomeANormalOrZeroQuote() throws Exception {
        replies.add(PRICE.replace("}}", """
                ,"prdy_ctrt":"","hts_avls":"0","stck_mxpr":"0","temp_stop_yn":"?"}}
                """));
        mvc.perform(request("quotes")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changePercent").doesNotExist())
                .andExpect(jsonPath("$.data.marketCapKrw").doesNotExist())
                .andExpect(jsonPath("$.data.upperLimitPrice").doesNotExist())
                .andExpect(jsonPath("$.data.temporarilyHalted").doesNotExist())
                .andExpect(jsonPath("$.data.managed").doesNotExist())
                .andExpect(jsonPath("$.data.marketWarning").value("UNKNOWN"));
    }

    @Test
    void currentPriceIncludesReported52WeekExtremesInOneRequest() throws Exception {
        replies.add("""
                {"rt_cd":"0","output":{"stck_shrn_iscd":"005930","stck_prpr":"183300",
                 "stck_oprc":"182000","stck_hgpr":"184400","stck_lwpr":"181600","acml_vol":"12345",
                 "w52_hgpr":"374500","w52_hgpr_date":"20260619","w52_hgpr_vrss_prpr_ctrt":"-51.05",
                 "w52_lwpr":"110900","w52_lwpr_date":"20251224","w52_lwpr_vrss_prpr_ctrt":"65.28"}}
                """);
        mvc.perform(request("quotes")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.high").value(184400))
                .andExpect(jsonPath("$.data.low").value(181600))
                .andExpect(jsonPath("$.data.week52High").value(374500))
                .andExpect(jsonPath("$.data.week52HighDate").value("2026-06-19"))
                .andExpect(jsonPath("$.data.changeFrom52WeekHighPct").value(-51.05))
                .andExpect(jsonPath("$.data.week52Low").value(110900))
                .andExpect(jsonPath("$.data.week52LowDate").value("2025-12-24"))
                .andExpect(jsonPath("$.data.changeFrom52WeekLowPct").value(65.28));
        assertEquals(List.of(Endpoint.PRICE), endpoints);
    }

    @Test
    void missing52WeekValuesDoNotHideARealZeroPercentChange() throws Exception {
        replies.add("""
                {"rt_cd":"0","output":{"stck_shrn_iscd":"005930","stck_prpr":"123",
                 "stck_oprc":"120","stck_hgpr":"123","stck_lwpr":"118","acml_vol":"100",
                 "w52_hgpr":"123","w52_hgpr_date":" ","w52_hgpr_vrss_prpr_ctrt":"0.00",
                 "w52_lwpr":"0","w52_lwpr_date":"00000000","w52_lwpr_vrss_prpr_ctrt":null}}
                """);
        mvc.perform(request("quotes")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.week52High").value(123))
                .andExpect(jsonPath("$.data.week52HighDate").doesNotExist())
                .andExpect(jsonPath("$.data.changeFrom52WeekHighPct").value(0.0))
                .andExpect(jsonPath("$.data.week52Low").doesNotExist())
                .andExpect(jsonPath("$.data.week52LowDate").doesNotExist())
                .andExpect(jsonPath("$.data.changeFrom52WeekLowPct").doesNotExist());
    }

    @ParameterizedTest
    @CsvSource({"prdy_ctrt,NaN", "hts_avls,9223372036854775807", "stck_llam,-1", "w52_hgpr,-1", "w52_lwpr_date,20260230", "w52_hgpr_vrss_prpr_ctrt,NaN"})
    void malformedQuoteDataUsesTheExistingUpstreamError(String key, String value) throws Exception {
        replies.add(PRICE.replace("}}", ",\"%s\":\"%s\"}}".formatted(key, value)));
        mvc.perform(request("quotes")).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("BAD_GATEWAY"));
    }

    @ParameterizedTest
    @CsvSource({"10,PRE_OPEN", "20,REGULAR", "21,CLOSING", "31,AFTER_HOURS", "40,AFTER_HOURS",
            "49,AFTER_HOURS_INDICATIVE", "00,UNKNOWN", "99,UNKNOWN"})
    void observedSession(String code, String phase) throws Exception {
        replies.add("""
                {"rt_cd":"0","output1":{"aspr_acpt_hour":"090001","new_mkop_cls_code":"%s"},
                "output2":{"stck_shrn_iscd":"005930"}}
                """.formatted(code));
        mvc.perform(request("market-status")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phase").value(phase))
                .andExpect(jsonPath("$.data.quoteTime").value("09:00:01+09:00"))
                .andExpect(jsonPath("$.data.tradingDay").doesNotExist())
                .andExpect(jsonPath("$.data.operatingCode").value(code));
        assertEquals(List.of(Endpoint.SESSION), endpoints);
    }

    @Test
    void investorFlowIsVenueScopedAndRejectsUnsupportedMarketsBeforeTransport() throws Exception {
        for (var path : List.of("investor-flow", "market-calendar", "vi-status"))
            mvc.perform(get(ROOT + path + "?venue=INTEGRATED")).andExpect(status().isBadRequest());
        for (var path : List.of("market-calendar", "vi-status"))
            mvc.perform(get(ROOT + path + "?venue=NXT")).andExpect(status().isBadRequest());
        replies.add("""
                {"rt_cd":"0","output":[{"stck_bsop_date":"20240103",
                 "prsn_ntby_qty":"-11","frgn_ntby_qty":"10","orgn_ntby_qty":"1"}]}
                """);
        mvc.perform(get(ROOT + "investor-flow?venue=NXT")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.asOf").value("2024-01-03"))
                .andExpect(jsonPath("$.data.oneDay.individual").value(-11))
                .andExpect(jsonPath("$.data.fiveDays").doesNotExist());
        assertEquals(List.of(Endpoint.INVESTOR), endpoints);
        assertEquals(Map.of("FID_INPUT_ISCD", "005930", "FID_COND_MRKT_DIV_CODE", "NX"), queries.getFirst());
    }

    @Test void industryComparisonOnlyIncludesMatchingLabelsAndDates() throws Exception {
        for (String peers : List.of("000660,000660","005930","abc","000001,000002,000003,000004,000005")) {
            mvc.perform(request("industry-comparison").param("peers", peers)).andExpect(status().isBadRequest());
        }
        assertTrue(queries.isEmpty());
        var base = PRICE.replace("}}", """
                ,"bstp_kor_isnm":"전기전자","prdy_ctrt":"-2.32","stck_bsop_date":"20240103"}}
                """);
        replies.add(base);
        replies.add(base.replace("005930", "000660").replace("-2.32","1.12"));
        replies.add(base.replace("005930", "035420").replace("전기전자","서비스"));
        replies.add(base.replace("005930", "000001").replace("20240103","20240102"));
        mvc.perform(request("industry-comparison").param("peers", "000660,035420,000001"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.members.length()").value(2))
                .andExpect(jsonPath("$.data.members[0].changePercent").value(-2.32))
                .andExpect(jsonPath("$.data.members[1].symbol").value("000660"))
                .andExpect(jsonPath("$.data.members[1].changePercent").value(1.12));
        assertEquals(4, queries.size());
    }

    @Test
    void pagesAreInclusiveOrderedAndDeduplicated() throws Exception {
        replies.add(page(BAR, BAR, BAR.replace("20240102", "20240101"), "{}"));
        replies.add(page(BAR, BAR.replace("20240102", "20240411"), BAR.replace("20240102", "20240412")));
        mvc.perform(request(DAILY)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.candles.length()").value(3))
                .andExpect(jsonPath("$.data.candles[0].tradingDay").value("2024-01-01"))
                .andExpect(jsonPath("$.data.candles[2].tradingDay").value("2024-04-11"))
                .andExpect(jsonPath("$.data.candles[1].close").value(123))
                .andExpect(jsonPath("$.data.basis").value("ADJUSTED"));
        assertEquals(List.of(Endpoint.HISTORY, Endpoint.HISTORY), endpoints);
        assertEquals("20240409", queries.getFirst().get("FID_INPUT_DATE_2"));
        assertEquals("20240410", queries.getLast().get("FID_INPUT_DATE_1"));
        assertEquals("0", queries.getLast().get("FID_ORG_ADJ_PRC"));
        assertEquals("D", queries.getLast().get("FID_PERIOD_DIV_CODE"));
    }

    @Test
    void fiveYearsOfAdjustedDailyBarsCoverEveryDateOnce() throws Exception {
        var start = LocalDate.of(2021, 12, 25);
        var end = LocalDate.of(2026, 12, 25);
        var format = DateTimeFormatter.BASIC_ISO_DATE;
        for (int i = 0; i < 19; i++) replies.add(EMPTY);
        mvc.perform(request("candles?period=DAILY&basis=ADJUSTED&from=" + start + "&to=" + end))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.basis").value("ADJUSTED"));
        assertEquals(19, queries.size());
        var next = start;
        for (var query : queries) {
            assertEquals("0", query.get("FID_ORG_ADJ_PRC"));
            assertEquals("D", query.get("FID_PERIOD_DIV_CODE"));
            assertEquals(next.format(format), query.get("FID_INPUT_DATE_1"));
            var last = LocalDate.parse(query.get("FID_INPUT_DATE_2"), format);
            assertFalse(last.isBefore(next) || last.isAfter(next.plusDays(99)));
            next = last.plusDays(1);
        }
        assertEquals(end.plusDays(1), next);
        mvc.perform(request("candles?period=DAILY&basis=ADJUSTED&from=2021-12-24&to=" + end))
                .andExpect(status().isBadRequest());
        assertEquals(19, queries.size());
    }

    @Test
    void emptyWeeklyRangeKeepsMetadataAndWholeWeekBoundaries() throws Exception {
        replies.add(EMPTY);
        replies.add(EMPTY);
        mvc.perform(request("candles?period=WEEKLY&basis=ORIGINAL&from=2023-01-04&to=2025-01-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.candles").isEmpty())
                .andExpect(jsonPath("$.data.from").value("2023-01-04"))
                .andExpect(jsonPath("$.data.to").value("2025-01-01"));
        assertEquals("W", queries.getFirst().get("FID_PERIOD_DIV_CODE"));
        assertEquals("1", queries.getFirst().get("FID_ORG_ADJ_PRC"));
        assertEquals("20241201", queries.getFirst().get("FID_INPUT_DATE_2"));
        assertEquals("20241202", queries.getLast().get("FID_INPUT_DATE_1"));
    }

    @Test void monthlyHistoryPagesByCompleteMonthsAndPreservesBasis() throws Exception {
        replies.add(EMPTY);
        replies.add(EMPTY);
        mvc.perform(request("candles?period=MONTHLY&basis=ADJUSTED&from=2015-01-31&to=2025-01-31"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.period").value("MONTHLY"))
                .andExpect(jsonPath("$.data.provisionalDays").doesNotExist());
        assertEquals("M",queries.getFirst().get("FID_PERIOD_DIV_CODE"));
        assertEquals("0",queries.getFirst().get("FID_ORG_ADJ_PRC"));
        assertEquals("20230430",queries.getFirst().get("FID_INPUT_DATE_2"));
        assertEquals("20230501",queries.getLast().get("FID_INPUT_DATE_1"));
    }

    @Test
    void badInputNeverReachesClient() throws Exception {
        for (var path : List.of(DAILY.replace("DAILY", "MINUTE"), DAILY.replace("ADJUSTED", "OTHER"),
                DAILY.replace("01-01", "02-30"), DAILY.replace("01-01", "05-01"),
                DAILY.replace("2024-01", "2000-01"), "candles")) {
            mvc.perform(request(path)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
        mvc.perform(get(ROOT + "quotes?venue=UN")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/stocks/abc/quotes?venue=KRX")).andExpect(status().isBadRequest());
        assertTrue(queries.isEmpty());
    }

    @Test
    void noAnonymousOrDefaultClient() throws Exception {
        for (var denied : List.of(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN)) {
            setup(Optional.of((symbol, venue) -> { throw new ResponseStatusException(denied); }))
                    .perform(request("quotes").param("userId", "12").param("accountId", "7"))
                    .andExpect(status().is(denied.value()));
        }
        setup(Optional.empty()).perform(request("quotes")).andExpect(status().isServiceUnavailable());
        setup(Optional.of((symbol, venue) -> Optional.empty())).perform(request("quotes"))
                .andExpect(status().isServiceUnavailable());
        assertTrue(queries.isEmpty());
    }

    @Test
    void verifiedSessionWithoutPrincipalCanSupplyOnlyCurrentPrice() throws Exception {
        var prices = setup(Optional.of((symbol, venue) -> Optional.of(() ->
                QuoteController.Price.currentOnly(symbol, venue, new BigDecimal("123.00")))));
        prices.perform(get(ROOT + "quotes?venue=NXT")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.venue").value("NXT"))
                .andExpect(jsonPath("$.data.price").value(123))
                .andExpect(jsonPath("$.data.open").doesNotExist())
                .andExpect(jsonPath("$.data.week52High").doesNotExist())
                .andExpect(jsonPath("$.data.week52Low").doesNotExist())
                .andExpect(jsonPath("$.data.week52HighDate").doesNotExist())
                .andExpect(jsonPath("$.data.week52LowDate").doesNotExist())
                .andExpect(jsonPath("$.data.changeFrom52WeekHighPct").doesNotExist())
                .andExpect(jsonPath("$.data.changeFrom52WeekLowPct").doesNotExist())
                .andExpect(jsonPath("$.data.volume").doesNotExist());
        for (var path : List.of("market-calendar", "vi-status", "investor-flow"))
            prices.perform(request(path)).andExpect(status().isServiceUnavailable());
        prices.perform(request(DAILY)).andExpect(status().isServiceUnavailable());
        prices.perform(request("market-status")).andExpect(status().isServiceUnavailable());
    }

    @Test
    void ownershipFailureDuringReadPreservesStatus() throws Exception {
        setup(Optional.of((symbol, venue) -> Optional.of(() -> {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "private details");
        }))).perform(request("quotes")).andExpect(status().isNotFound())
                .andExpect(content().string(not(containsString("private details"))));
    }

    @Test
    void noPriceIsDistinctFromBrokenResponse() throws Exception {
        replies.add("{\"rt_cd\":\"0\",\"output\":{}}");
        mvc.perform(request("quotes")).andExpect(status().isNotFound());
        for (var bad : List.of(PRICE.replace("005930", "000660"), PRICE.replace("123", "-1"), "{}")) {
            replies.add(bad);
            mvc.perform(request("quotes")).andExpect(status().isBadGateway());
        }
    }

    @Test
    void conflictingRowsAreRejected() throws Exception {
        replies.add(page(BAR, BAR.replace("12345", "456")));
        replies.add(EMPTY);
        mvc.perform(request(DAILY)).andExpect(status().isBadGateway());
        assertEquals(1, queries.size());
    }

    @Test
    void laterFailureNeverReturnsPartialDataOrDetails() throws Exception {
        replies.add(page(BAR));
        replies.add("{\"rt_cd\":\"1\",\"msg1\":\"private details\"}");
        replies.add(page(BAR));
        for (int i = 0; i < 2; i++) {
            mvc.perform(request(DAILY)).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("BAD_GATEWAY"))
                    .andExpect(jsonPath("$.data").doesNotExist())
                    .andExpect(content().string(not(containsString("private details"))));
        }
        assertEquals(4, queries.size());
    }
}
