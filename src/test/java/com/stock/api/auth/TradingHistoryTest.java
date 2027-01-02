package com.stock.api.auth;

import com.stock.api.kis.KisCredentials;
import com.stock.api.kis.MockKisConfig;
import com.stock.api.order.TradingHistorySync;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"market.server.sharing-enabled=true", "market.server.app-key=market-key",
        "market.server.app-secret=market-secret"})
@ActiveProfiles("local")
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
class TradingHistoryTest {
    @Autowired MockMvc mvc;
    @Autowired MockKisConfig.Stub kis;
    @Autowired SocialUserService users;
    @Autowired BrokerAccountService accounts;
    @Autowired TradingHistorySync sync;
    @Autowired JdbcTemplate db;
    private long owner, account;
    private String base;
    private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
    private final LocalDate yesterday = today.minusDays(1);
    private final MockHttpSession session = new MockHttpSession();

    @BeforeEach void setup() {
        owner = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        db.update("UPDATE users SET status='ACTIVE' WHERE id=?", owner);
        kis.reset();
        kis.reply(MockKisConfig.TOKEN);
        kis.reply(MockKisConfig.EMPTY);
        account = accounts.connect(owner, new KisCredentials("REAL", "fixture-key", "fixture-secret",
                "00123456", "01", "demo-user"), true).accountId();
        kis.reset();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, true));
        base = "/api/accounts/" + account + "/";
    }

    @AfterEach void cleanup() {
        db.update("DELETE FROM trading_history_days WHERE broker_account_id=?", account);
        db.update("DELETE FROM live_orders WHERE account_id=?", account);
        if (!accounts.list(owner).isEmpty()) accounts.disconnect(owner, account);
        db.update("DELETE FROM broker_accounts WHERE user_id=?", owner);
        db.update("DELETE FROM users WHERE id=?", owner);
        kis.reset();
    }

    private MockHttpServletRequestBuilder read(String path, LocalDate from, LocalDate to) {
        return get(base + path).session(session).param("from", from.toString()).param("to", to.toString());
    }

    private String date(LocalDate day) { return day.format(DateTimeFormatter.BASIC_ISO_DATE); }

    private String order(LocalDate day, String number) {
        return """
                {"ord_dt":"%s","ord_tmd":"100000","ord_gno_brno":"00012","odno":"%s",
                 "orgn_odno":"0000000000","excg_id_dvsn_cd":"KRX","pdno":"005930","prdt_name":"삼성전자",
                 "sll_buy_dvsn_cd":"02","ord_qty":"10","ord_unpr":"70000","tot_ccld_qty":"3",
                 "rmn_qty":"7","cncl_yn":"N","cnc_cfrm_qty":"0","rjct_qty":"0","tot_ccld_amt":"210000"}
                """.formatted(date(day), number);
    }

    private String sale(LocalDate day, String symbol, String profit) {
        return """
                {"trad_dt":"%s","pdno":"%s","trad_dvsn_name":"현금","loan_dt":"00000000",
                 "pchs_unpr":"70000.25","buy_qty":"0","buy_amt":"0","sll_qty":"2","sll_amt":"144000",
                 "sll_pric":"72000","rlzt_pfls":"%s","fee":"20","tl_tax":"30"}
                """.formatted(date(day), symbol, profit);
    }

    private String page(String... rows) {
        return """
                {"rt_cd":"0","output1":[%s],"ctx_area_fk100":"fk ","ctx_area_nk100":"next+2"}
                """.formatted(String.join(",", rows));
    }

    private void collect(LocalDate day, int minute) {
        var seoul = ZoneId.of("Asia/Seoul");
        var clock = Clock.fixed(day.atTime(20, minute).atZone(seoul).toInstant(), seoul);
        sync.collectNext(new KisAccountResolver.Binding(owner, account), clock);
    }

    private int days() {
        return db.queryForObject("SELECT count(*) FROM trading_history_days WHERE broker_account_id=?",
                Integer.class, account);
    }

    @Test void collectsClosedDatesAndReadsFilteredHistoryWithoutContactingBroker() throws Exception {
        var id = UUID.randomUUID();
        db.update("""
                INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,
                    quantity,limit_price,state,broker_branch,broker_order_no)
                VALUES (?,?,?,gen_random_uuid(),?,'005930','BUY',10,70000,'PARTIALLY_FILLED','00012','0000000007')
                """, id, owner, account, yesterday);
        kis.reply(page(order(yesterday, "0000000007")));
        kis.reply(200, page(sale(yesterday, "005930", "300")), "F");
        kis.reply(page(sale(yesterday, "000660", "")));
        collect(today, 9);
        assertEquals(30, days());
        assertTrue(kis.requests.getFirst().contains("INQR_STRT_DT=" + date(today.minusDays(30))
                + "&INQR_END_DT=" + date(yesterday)));
        kis.reset();
        mvc.perform(read("orders", today.minusDays(30), yesterday).param("side", "BUY")
                        .param("status", "PARTIALLY_FILLED").param("symbol", "005930"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.source").value("STORED"))
                .andExpect(jsonPath("$.data.orders.length()").value(1))
                .andExpect(jsonPath("$.data.orders[0].orderId").value(id.toString()))
                .andExpect(jsonPath("$.data.orders[0].orderedAt").value(yesterday + "T10:00:00+09:00"))
                .andExpect(jsonPath("$.data.orders[0].filledQuantity").value(3))
                .andExpect(jsonPath("$.data.orders[0].cancelable").value(false))
                .andExpect(jsonPath("$.data.orders[0].branch").doesNotExist());
        mvc.perform(read("orders", yesterday, yesterday).param("side", "SELL"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.orders").isEmpty());
        mvc.perform(read("trade-profits", yesterday, yesterday).param("symbol", "005930"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.source").value("STORED"))
                .andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(300))
                .andExpect(jsonPath("$.data.totals.taxKrw").value(30))
                .andExpect(jsonPath("$.data.trades[0].purchasePriceKrw").value(70000.25));
        mvc.perform(read("trade-profits", yesterday, yesterday))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(nullValue()));
        mvc.perform(read("trade-profits", yesterday.minusDays(1), yesterday.minusDays(1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.source").value("STORED"))
                .andExpect(jsonPath("$.data.trades").isEmpty()).andExpect(jsonPath("$.data.totals.feeKrw").value(0));
        var other = new MockHttpSession();
        other.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner + 1, true));
        mvc.perform(read("orders", yesterday, yesterday).session(other)).andExpect(status().isNotFound());
        accounts.disconnect(owner, account);
        mvc.perform(read("trade-profits", yesterday, yesterday)).andExpect(status().isNotFound());
        assertTrue(kis.requests.isEmpty());
        assertEquals(30, days());
    }

    @Test void keepsSorAndInternalOrderDivisionWithoutEnablingCancellation() throws Exception {
        kis.reply(page(order(yesterday, "0000000007").replace("\"KRX\"", "\"SOR\",\"ord_dvsn_cd\":\"00\"")));
        kis.reply(page());
        collect(today, 9);
        assertEquals("00", db.queryForObject("""
                SELECT division FROM broker_order_history o JOIN trading_history_days d ON o.day_id = d.id
                WHERE d.broker_account_id = ? AND d.is_current
                """, String.class, account));
        mvc.perform(read("orders", yesterday, yesterday)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orders[0].venue").value("SOR"))
                .andExpect(jsonPath("$.data.orders[0].division").doesNotExist())
                .andExpect(jsonPath("$.data.orders[0].cancelable").value(false));
        assertEquals(2, kis.requests.size());
    }

    @Test void retriesFailedBlockAndNeverMixesStoredRowsWithPartialCoverage() throws Exception {
        kis.reply(page(order(yesterday, "0000000007")));
        kis.reply(200, page(sale(yesterday, "005930", "300")), "F");
        kis.reply(page());
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> collect(today, 9)).getStatusCode().value());
        assertEquals(0, days());
        kis.reset();
        kis.reply(page(order(yesterday, "0000000007")));
        kis.reply(page(sale(yesterday, "005930", "300")));
        collect(today, 9);
        assertEquals(30, days());
        kis.reply(page(sale(yesterday, "005930", "500"), sale(today, "005930", "-200")));
        mvc.perform(read("trade-profits", yesterday, today)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("BROKER"))
                .andExpect(jsonPath("$.data.trades.length()").value(2))
                .andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(300));
        assertTrue(kis.requests.getLast().contains("INQR_STRT_DT=" + date(yesterday) + "&INQR_END_DT=" + date(today)));
        assertEquals(30, days());
        kis.reply(page());
        kis.reply(page(sale(today, "005930", "bad")));
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> collect(today, 10)).getStatusCode().value());
        mvc.perform(read("trade-profits", yesterday, yesterday)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("STORED"))
                .andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(300));
        assertEquals(30, days());
    }

    @Test void rechecksSevenDaysAndKeepsOnlyChangedRevisionsOutOfCurrentTotals() throws Exception {
        var earlier = yesterday.minusDays(1);
        kis.reply(page(order(earlier, "0000000001"), order(yesterday, "0000000002")));
        kis.reply(page(sale(earlier, "005930", "100"), sale(yesterday, "005930", "300")));
        collect(today, 9);
        kis.reset();
        kis.reply(page(order(yesterday, "0000000002"), order(earlier, "0000000001")));
        kis.reply(page(sale(earlier, "005930", "100"), sale(yesterday, "005930", "270")));
        collect(today, 10);
        assertTrue(kis.requests.getFirst().contains("INQR_STRT_DT=" + date(today.minusDays(6))
                + "&INQR_END_DT=" + date(today)));
        assertEquals(32, days()); // 30 original days, today, and a new revision of yesterday.
        assertEquals(300L, db.queryForObject("""
                SELECT realized_profit_krw FROM broker_trade_profits t JOIN trading_history_days d ON t.day_id = d.id
                WHERE d.broker_account_id = ? AND NOT d.is_current
                """, Long.class, account));
        mvc.perform(read("trade-profits", earlier, today)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(370))
                .andExpect(jsonPath("$.data.totals.feeKrw").value(40));
        mvc.perform(read("orders", earlier, today)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orders.length()").value(2));
        assertEquals(2, kis.requests.size());
    }

    @Test void withoutOptInOnlyTheConnectionDayAndLaterCanBeFetched() throws Exception {
        db.update("UPDATE broker_accounts SET history_consent_at = NULL WHERE id = ?", account);
        collect(today, 9);
        for (String endpoint : List.of("orders", "trade-profits")) {
            mvc.perform(read(endpoint, yesterday, today)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("HISTORY_CONSENT_REQUIRED"));
        }
        assertTrue(kis.requests.isEmpty());
        kis.reply(page());
        kis.reply(page());
        collect(today, 10);
        assertEquals(1, days());
        assertTrue(kis.requests.getLast().contains("INQR_STRT_DT=" + date(today)));
    }

    @Test void revocationDuringCollectionPreventsSavingTheWholeResponse() {
        kis.reply(page());
        kis.reply(() -> {
            db.update("UPDATE broker_accounts SET history_consent_at=NULL WHERE id=?", account);
            return page();
        });
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> collect(today, 9)).getStatusCode().value());
        assertEquals(0, days());
    }

    @Test void ignoresDecimalScaleOnRecheckButRevisesAnActualPriceChange() {
        var day = yesterday.minusDays(1);
        String receipt = order(day, "0000000007");
        String trade = sale(day, "005930", "300").replace("\"fee\":", "\"pfls_rt\":\"0.50\",\"fee\":");
        kis.reply(page(receipt));
        kis.reply(page(trade));
        collect(yesterday, 9);
        assertEquals(30, days());

        String padded = receipt.replace("\"70000\"", "\"70000.00\"").replace("\"210000\"", "\"210000.0\"");
        kis.reply(page(padded));
        kis.reply(page(trade.replace("70000.25", "70000.2500").replace("72000", "72000.0")
                .replace("0.50", "0.5")));
        collect(yesterday, 10);
        assertEquals(31, days());
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM trading_history_days d
                JOIN broker_order_history o ON o.day_id=d.id JOIN broker_trade_profits t ON t.day_id=d.id
                WHERE d.broker_account_id=? AND d.trading_day=? AND d.is_current AND d.checked_at>d.fetched_at
                  AND scale(o.order_price_krw)=0 AND scale(t.purchase_price_krw)=2 AND scale(t.profit_rate_pct)=2
                """, Integer.class, account, day));

        kis.reply(page(receipt));
        kis.reply(page(trade.replace("70000.25", "70000.26")));
        collect(today, 10);
        assertEquals(33, days());
        assertEquals(List.of("70000.25", "70000.26"), db.queryForList("""
                SELECT t.purchase_price_krw::text FROM broker_trade_profits t
                JOIN trading_history_days d ON t.day_id=d.id
                WHERE d.broker_account_id=? AND d.trading_day=? ORDER BY d.is_current
                """, String.class, account, day));
    }

    @Test void distinguishesMissingRateFromConfirmedZeroOnRecheck() {
        String trade = sale(yesterday, "005930", "0");
        kis.reply(page());
        kis.reply(page(trade));
        collect(today, 9);
        kis.reply(page());
        kis.reply(page(trade.replace("\"fee\":", "\"pfls_rt\":\"0.00\",\"fee\":")));
        collect(today, 10);
        assertEquals(List.of(false, true), db.queryForList("""
                SELECT t.profit_rate_pct IS NOT NULL FROM broker_trade_profits t
                JOIN trading_history_days d ON t.day_id=d.id
                WHERE d.broker_account_id=? AND d.trading_day=? ORDER BY d.is_current
                """, Boolean.class, account, yesterday));
    }

    @Test void resumesBackfillAcrossArchiveBoundaryAndStopsWhenAllDaysAreCovered() {
        var first = today.minusDays(365);
        var cutoff = today.minusMonths(3);
        for (var end = today; !end.isBefore(first); end = end.minusDays(30)) {
            var start = end.minusDays(29).isBefore(first) ? first : end.minusDays(29);
            kis.reset();
            if (!end.isBefore(cutoff)) kis.reply(page());
            if (start.isBefore(cutoff)) kis.reply(page());
            kis.reply(page());
            collect(today, 10);
            assertTrue(kis.requests.getLast().contains("INQR_STRT_DT=" + date(start) + "&INQR_END_DT=" + date(end)));
        }
        kis.reset();
        collect(today, 15);
        assertEquals(366, days());
        assertTrue(kis.requests.isEmpty());
    }

    @Test void discardsBothHistoriesIfAccountDisconnectsBeforeCommit() {
        kis.reply(page(order(yesterday, "0000000001")));
        kis.reply(() -> {
            accounts.disconnect(owner, account);
            return page(sale(yesterday, "005930", "100"));
        });
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> collect(today, 9)).getStatusCode().value());
        assertEquals(0, days());
    }

    @Test void switchesTrAtThreeMonthsAndLinksOnlyTheMatchingDay() throws Exception {
        var split = today.minusMonths(3);
        var old = split.minusDays(1);
        var id = UUID.randomUUID();
        db.update("""
                INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,
                    quantity,limit_price,state,broker_branch,broker_order_no)
                VALUES (?,?,?,gen_random_uuid(),?,'005930','BUY',10,70000,'PARTIALLY_FILLED','00012','0000000007')
                """, id, owner, account, split);
        kis.reply(200, page(order(split, "0000000007")), "F");
        kis.reply(200, page(order(today, "0000000009")), "E");
        kis.reply(200, page(order(old, "0000000007")), "E");
        mvc.perform(read("orders", old, today).param("symbol", "005930")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.from").value(old.toString()))
                .andExpect(jsonPath("$.data.to").value(today.toString()))
                .andExpect(jsonPath("$.data.orders.length()").value(3))
                .andExpect(jsonPath("$.data.orders[0].orderNo").value("0000000009"))
                .andExpect(jsonPath("$.data.orders[1].orderId").value(id.toString()))
                .andExpect(jsonPath("$.data.orders[1].cancelable").value(false))
                .andExpect(jsonPath("$.data.orders[1].filledQuantity").value(3))
                .andExpect(jsonPath("$.data.orders[1].branch").doesNotExist())
                .andExpect(jsonPath("$.data.orders[2].orderId").value(nullValue()))
                .andExpect(content().string(not(containsString("00123456"))));
        assertEquals(3, kis.requests.size());
        assertTrue(kis.requests.getFirst().contains("INQR_STRT_DT=" + date(split) + "&INQR_END_DT=" + date(today)));
        assertTrue(kis.requests.get(1).contains("CTX_AREA_FK100=fk%20&CTX_AREA_NK100=next%2B2 TTTC0081R N"));
        assertTrue(kis.requests.getLast().contains("INQR_STRT_DT=" + date(old) + "&INQR_END_DT=" + date(old)));
        assertTrue(kis.requests.getLast().contains("CTX_AREA_FK100=&CTX_AREA_NK100= CTSC9215R "));
        assertTrue(kis.requests.stream().allMatch(r -> r.startsWith("GET ") && r.contains("PDNO=005930")));
    }

    @Test void filtersAfterReadingAllPagesAndRejectsPartialOrDuplicateHistory() throws Exception {
        String first = order(today, "0000000007");
        String second = order(today, "0000000008").replace("\"02\"", "\"01\"");
        kis.reply(200, page(first), "M");
        kis.reply(page(second));
        mvc.perform(read("orders", today, today).param("side", "SELL").param("status", "PARTIALLY_FILLED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.orders.length()").value(1))
                .andExpect(jsonPath("$.data.orders[0].orderNo").value("0000000008"));
        kis.reply(200, page(first), "M");
        kis.reply(page(first));
        mvc.perform(read("orders", today, today)).andExpect(status().isBadGateway());
        kis.reply(page(first));
        kis.reply(504, "{}", "");
        mvc.perform(read("orders", today.minusMonths(5), today)).andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.data").doesNotExist());
        kis.reply(page(first));
        mvc.perform(read("orders", yesterday, yesterday)).andExpect(status().isBadGateway());
    }

    @Test void separatesBuysFromRealizedSalesAndNeverAddsRepeatedPageTotals() throws Exception {
        String buy = """
                {"trad_dt":"%s","pdno":"005930","trad_dvsn_name":"현금",
                 "buy_qty":"2","buy_amt":"300000","sll_qty":"0","sll_amt":"0","fee":"10","tl_tax":"0"}
                """.formatted(date(yesterday));
        String summary = "\"output2\":{\"tot_rlzt_pfls\":\"-700\"},\"output1\"";
        kis.reply(200, page(buy).replace("\"output1\"", summary), "F");
        kis.reply(page(sale(today, "005930", "300"), sale(today, "000660", "-1000"))
                .replace("\"output1\"", summary));
        mvc.perform(read("trade-profits", yesterday, today)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.environment").value("REAL"))
                .andExpect(jsonPath("$.data.fetchedAt").isNotEmpty())
                .andExpect(jsonPath("$.data.trades.length()").value(3))
                .andExpect(jsonPath("$.data.trades[0].purchasePriceKrw").value(70000.25))
                .andExpect(jsonPath("$.data.trades[0].symbol").value("000660"))
                .andExpect(jsonPath("$.data.daily[0].tradingDay").value(today.toString()))
                .andExpect(jsonPath("$.data.daily[0].totals.realizedProfitKrw").value(-700))
                .andExpect(jsonPath("$.data.daily[1].totals.realizedProfitKrw").value(0))
                .andExpect(jsonPath("$.data.bySymbol.length()").value(2))
                .andExpect(jsonPath("$.data.bySymbol[0].totals.realizedProfitKrw").value(-1000))
                .andExpect(jsonPath("$.data.bySymbol[1].symbol").value("005930"))
                .andExpect(jsonPath("$.data.bySymbol[1].totals.realizedProfitKrw").value(300))
                .andExpect(jsonPath("$.data.bySymbol[1].totals.buyAmountKrw").value(300000))
                .andExpect(jsonPath("$.data.bySymbol[1].totals.feeKrw").value(30))
                .andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(-700))
                .andExpect(jsonPath("$.data.totals.buyAmountKrw").value(300000))
                .andExpect(jsonPath("$.data.totals.sellAmountKrw").value(288000))
                .andExpect(jsonPath("$.data.totals.feeKrw").value(50))
                .andExpect(jsonPath("$.data.totals.taxKrw").value(60));
        assertEquals(2, kis.requests.size());
        assertTrue(kis.requests.getFirst().contains("INQR_STRT_DT=" + date(yesterday) + "&INQR_END_DT=" + date(today)));
        assertTrue(kis.requests.getLast().contains("CTX_AREA_FK100=fk%20&CTX_AREA_NK100=next%2B2 TTTC8715R N"));
    }

    @Test void distinguishesMissingProfitFromZeroAndOnlyUsesVerifiedPeriodTotals() throws Exception {
        String row = sale(today, "0001A0", "");
        kis.reply(page(row));
        mvc.perform(read("trade-profits", today, today).param("symbol","0001A0"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(nullValue()));
        assertTrue(kis.requests.getFirst().contains("PDNO=0001A0"));
        kis.reply(page(sale(today, "0001A0", "0")));
        mvc.perform(read("trade-profits", today, today)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(0));
        String summary = """
                {"rt_cd":"0","output1":[%s],"output2":[{"buyqty_smtl":"0","buy_tr_amt_smtl":"0",
                  "sll_qty_smtl":"2","sll_tr_amt_smtl":"144000","tot_rlzt_pfls":"250"}]}
                """.formatted(row);
        kis.reply(summary);
        mvc.perform(read("trade-profits", today, today)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(250))
                .andExpect(jsonPath("$.data.daily[0].totals.realizedProfitKrw").value(nullValue()))
                .andExpect(jsonPath("$.data.trades[0].realizedProfitKrw").value(nullValue()));
        kis.reply(summary.replace("\"sll_qty_smtl\":\"2\"", "\"sll_qty_smtl\":\"3\""));
        mvc.perform(read("trade-profits", today, today)).andExpect(status().isBadGateway());
        kis.reply(page());
        mvc.perform(read("trade-profits", today, today)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trades").isEmpty()).andExpect(jsonPath("$.data.daily").isEmpty())
                .andExpect(jsonPath("$.data.totals.realizedProfitKrw").value(0));
    }

    @Test void rejectsWrongSymbolMalformedProfitAndRepeatedCursor() throws Exception {
        String row = sale(today, "005930", "80");
        kis.reply(page(row));
        mvc.perform(read("trade-profits", today, today).param("symbol", "000660")).andExpect(status().isBadGateway());
        kis.reply(page(sale(today, "005930", "1.23")));
        mvc.perform(read("trade-profits", today, today)).andExpect(status().isBadGateway());
        kis.reply(page(row, row));
        mvc.perform(read("trade-profits", today, today)).andExpect(status().isBadGateway());
        kis.reply(200, page(row), "M");
        kis.reply(200, page(sale(yesterday, "005930", "100")), "M");
        mvc.perform(read("trade-profits", yesterday, today)).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("BAD_GATEWAY")).andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test void tokenExpiryWhileReadingArchivesRestartsTheEntirePeriod() throws Exception {
        var start = today.minusDays(365);
        kis.reply(page(order(today, "0000000001")));
        kis.reply(403, "{\"msg_cd\":\"EGW00123\"}", "");
        kis.reply(MockKisConfig.TOKEN.replace("sample-token", "renewed"));
        kis.reply(page(order(today, "0000000002")));
        kis.reply(page(order(start, "0000000003")));
        mvc.perform(read("orders", start, today)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orders.length()").value(2))
                .andExpect(jsonPath("$.data.orders[0].orderNo").value("0000000002"))
                .andExpect(jsonPath("$.data.orders[1].orderNo").value("0000000003"));
        assertEquals(5, kis.requests.size());
        assertTrue(kis.requests.get(3).contains("TTTC0081R"));
        assertTrue(kis.requests.get(4).contains("CTSC9215R"));
    }

    @Test void discardsAResponseIfTheAccountWasDisconnectedInFlight() throws Exception {
        kis.reply(() -> {
            accounts.disconnect(owner, account);
            return page(sale(today, "005930", "100"));
        });
        mvc.perform(read("trade-profits", today, today)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test void validatesScopeBeforeCallingTheBroker() throws Exception {
        for (String path : List.of("orders", "trade-profits")) {
            mvc.perform(get(base + path)).andExpect(status().isUnauthorized());
            mvc.perform(get(base + path).session(session)).andExpect(status().isBadRequest());
            mvc.perform(read(path, today, yesterday)).andExpect(status().isBadRequest());
            mvc.perform(read(path, today, today.plusDays(1))).andExpect(status().isBadRequest());
            mvc.perform(read(path, today.minusDays(366), today)).andExpect(status().isBadRequest());
            mvc.perform(read(path, today, today).param("symbol", "bad")).andExpect(status().isBadRequest());
            var other = new MockHttpSession();
            other.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner + 1, true));
            mvc.perform(read(path, today, today).session(other)).andExpect(status().isNotFound());
            other.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, false));
            mvc.perform(read(path, today, today).session(other)).andExpect(status().isForbidden());
        }
        mvc.perform(read("orders", today, today).param("status", "bad")).andExpect(status().isBadRequest());
        accounts.disconnect(owner, account);
        mvc.perform(read("trade-profits", today, today)).andExpect(status().isNotFound());
        assertTrue(kis.requests.isEmpty());
    }
}
