package com.stock.api.auth;

import com.stock.api.kis.KisCredentials;
import com.stock.api.kis.MockKisConfig;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import org.springframework.test.web.servlet.ResultActions;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"market.server.sharing-enabled=true", "market.server.app-key=market-key",
        "market.server.app-secret=market-secret"})
@ActiveProfiles("local")
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
class LiveSettlementTest {
    @Autowired MockMvc mvc;
    @Autowired com.stock.api.kis.KisServerQuotes quotes;
    @Autowired MockKisConfig.Stub kis;
    @Autowired SocialUserService users;
    @Autowired BrokerAccountService accounts;
    @Autowired JdbcTemplate db;
    private final UUID id = UUID.randomUUID();
    private final UUID purchase = UUID.randomUUID();
    private final LocalDate day = LocalDate.now(ZoneId.of("Asia/Seoul")).minusDays(1);
    private final String date = day.format(DateTimeFormatter.BASIC_ISO_DATE);
    private long owner, account;
    private String path;
    private final String order = """
            {"excg_id_dvsn_cd":"KRX","ord_dt":"%s","ord_tmd":"100000","ord_gno_brno":"00012","odno":"0000000007",
            "orgn_odno":"0000000000","pdno":"0001A0","sll_buy_dvsn_cd":"01","ord_qty":"3",
            "ord_unpr":"70000","tot_ccld_qty":"3","rmn_qty":"0","cncl_yn":"N","cnc_cfrm_qty":"0",
            "rjct_qty":"0","tot_ccld_amt":"210300.00"}
            """.formatted(date);
    private final String row = """
            {"trad_dt":"%s","pdno":"0001A0","trad_dvsn_name":"현금","buy_qty":"0","buy_amt":"0",
            "sll_qty":"3","sll_amt":"210300","fee":"5","tl_tax":"410","loan_dt":"00000000"}
            """.formatted(date);

    @BeforeEach void setup() {
        owner = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        kis.reset();
        kis.reply(MockKisConfig.TOKEN);
        kis.reply(MockKisConfig.EMPTY);
        account = accounts.connect(owner, new KisCredentials("REAL", "fixture-key","fixture-secret",
                "00123456","01","demo-user")).accountId();
        kis.reset();
        db.update("""
                INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,quantity,
                    limit_price,estimated_price,state,broker_branch,broker_order_no)
                VALUES (?,?,?,?,?,'0001A0','SELL',3,70000,70000,'FILLED','00012','0000000007')
                """, id, owner, account, UUID.randomUUID(), day);
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state)
                VALUES (?,3,0,0,0,'FILLED')
                """, id);
        path = "/api/accounts/" + account + "/live-orders/" + id + "/settlement";
    }

    @AfterEach void cleanup() {
        db.update("DELETE FROM live_execution_notices WHERE order_id=?",purchase);
        db.update("DELETE FROM live_executions WHERE order_id=?",purchase);
        db.update("DELETE FROM live_orders WHERE id=?",purchase);
        db.update("DELETE FROM live_executions WHERE order_id=?", id);
        db.update("DELETE FROM live_orders WHERE id=?", id);
        accounts.disconnect(owner, account);
        db.update("DELETE FROM broker_accounts WHERE user_id=?", owner);
        db.update("DELETE FROM users WHERE id=?", owner);
        kis.reset();
    }

    private MockHttpSession login(long user, boolean consent) {
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(user, consent));
        return session;
    }

    private ResultActions check(String orders, String profit, String expected) throws Exception {
        return checkResponse(orders, profit == null ? null : "{\"rt_cd\":\"0\",\"output1\":[" + profit + "]}", expected);
    }

    private ResultActions checkResponse(String orders, String profitResponse, String expected) throws Exception {
        kis.reset();
        kis.reply("{\"rt_cd\":\"0\",\"output1\":[" + orders + "]}");
        if (profitResponse != null) kis.reply(profitResponse);
        var result = mvc.perform(get(path).session(login(owner, true))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.status").value(expected))
                .andExpect(jsonPath("$.data.branch").doesNotExist());
        assertEquals(profitResponse == null ? 1 : 2, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(q -> q.startsWith("GET ") && q.contains("INQR_STRT_DT=" + date)));
        return result;
    }

    private void assertCashMismatch(String orders, String response) throws Exception {
        checkResponse(orders, response, "MISMATCH")
                .andExpect(jsonPath("$.data.matchedFeeKrw").doesNotExist())
                .andExpect(jsonPath("$.data.matchedTaxKrw").doesNotExist())
                .andExpect(jsonPath("$.data.cashAmountKrw").doesNotExist())
                .andExpect(jsonPath("$.data.observed").doesNotExist());
    }

    @Test void singleSaleChecksBrokerSettlementAmount() throws Exception {
        var response = """
                {"rt_cd":"0","output1":[%s],
                 "output2":{"buyqty_smtl":"0","buy_tr_amt_smtl":"0","buy_excc_amt_smtl":"0",
                            "sll_qty_smtl":"3","sll_tr_amt_smtl":"210300","sll_excc_amt_smtl":"209885"}}
                """.formatted(row);
        checkResponse(order, response, "MATCHED").andExpect(jsonPath("$.data.cashAmountKrw").value(209885));
        assertCashMismatch(order, response.replace("209885", "209886"));
        checkResponse(order, response.replace("209885", ""), "MATCHED")
                .andExpect(jsonPath("$.data.cashAmountKrw").value(209885));
    }

    @Test void singlePurchaseChecksBrokerSettlementAmount() throws Exception {
        db.update("UPDATE live_orders SET side='BUY',broker_order_no='0000000006' WHERE id=?", id);
        var response = """
                {"rt_cd":"0","output1":[{"trad_dt":"%s","pdno":"0001A0","trad_dvsn_name":"현금",
                 "buy_qty":"3","buy_amt":"210000","sll_qty":"0","sll_amt":"0","fee":"10","tl_tax":"0"}],
                 "output2":{"buyqty_smtl":"3","buy_tr_amt_smtl":"210000","buy_excc_amt_smtl":"210010",
                            "sll_qty_smtl":"0","sll_tr_amt_smtl":"0","sll_excc_amt_smtl":"0"}}
                """.formatted(date);
        checkResponse(buy, response, "MATCHED").andExpect(jsonPath("$.data.cashAmountKrw").value(210010));
        assertCashMismatch(buy, response.replace("210010", "210009"));
    }

    @Test void validatesExchangeAndCumulativeValueBeforeReadingCosts() throws Exception {
        check(order.replace("KRX", "NXT"), null, "MISMATCH");
        check(order.replace("KRX", ""), null, "MISMATCH");
        db.update("UPDATE live_orders SET venue='NXT' WHERE id=?", id);
        var nxt = order.replace("KRX", "NXT");
        check(nxt, row, "MATCHED");
        db.update("UPDATE live_executions SET alert_kind='FILL',filled_amount_krw=210299 WHERE order_id=?", id);
        check(nxt, null, "MISMATCH");
    }

    @Test void readOnlySnapshotsRefreshWithoutChangingTheDraftOrDoubleCounting() throws Exception {
        check(order, "", "PENDING").andExpect(jsonPath("$.data.matchedFeeKrw").doesNotExist())
                .andExpect(jsonPath("$.data.filledAmountKrw").value(210300))
                .andExpect(jsonPath("$.data.pendingReason").value("PROFIT_HISTORY"));
        check(order, row.replace("\"fee\":\"5\"", "\"fee\":\"\""), "PARTIAL")
                .andExpect(jsonPath("$.data.matchedFeeKrw").doesNotExist())
                .andExpect(jsonPath("$.data.cashAmountKrw").doesNotExist())
                .andExpect(jsonPath("$.data.matchedTaxKrw").value(410));
        for (int i=0; i<2; i++) {
            check(order, row, "MATCHED")
                    .andExpect(jsonPath("$.data.matchedFeeKrw").value(5))
                    .andExpect(jsonPath("$.data.filledAmountKrw").value(210300))
                    .andExpect(jsonPath("$.data.cashAmountKrw").value(209885));
        }
        assertEquals(1, db.queryForObject("SELECT count(*) FROM live_executions WHERE order_id=?", Integer.class,id));
    }

    @Test void cannotAttributeACombinedOrConflictingAmount() throws Exception {
        check(order + "," + order.replace("0000000007","0000000008"), null, "AMBIGUOUS");
        check(order.replace("00012","00011"), null, "MISMATCH");
        check(order.replace("0000000007","0000000009"), null, "MISMATCH");
        check(order, row + "," + row, "AMBIGUOUS");
        check(order, row.replace("00000000","20260101"), "AMBIGUOUS");
        check(order, row.replace("210300","210000"), "MISMATCH")
                .andExpect(jsonPath("$.data.matchedFeeKrw").doesNotExist());
        check(order, row.replace("\"sll_qty\":\"3\"", "\"sll_qty\":\"2\""), "MISMATCH");
        check(order, row.replace("\"buy_qty\":\"0\",\"buy_amt\":\"0\"", "\"buy_qty\":\"1\",\"buy_amt\":\"10\""), "AMBIGUOUS");
    }

    @Test void neverCallsBrokerForForeignOrUnconfirmedOrders() throws Exception {
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).session(login(owner,false))).andExpect(status().isForbidden());
        mvc.perform(get(path).session(login(owner+1,true))).andExpect(status().isNotFound());
        mvc.perform(get(path.replace(id.toString(),UUID.randomUUID().toString())).session(login(owner,true)))
                .andExpect(status().isNotFound());
        db.update("UPDATE live_orders SET state='OPEN' WHERE id=?",id);
        mvc.perform(get(path).session(login(owner,true))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PENDING"));
        assertTrue(kis.requests.isEmpty());
    }

    private final String buy = order.replace("0000000007","0000000006").replace("100000","095900")
            .replace("\"01\"","\"02\"").replace("210300.00","210000.00");
    private final String pair = """
            {"rt_cd":"0","output1":[{"trad_dt":"%s","pdno":"0001A0","trad_dvsn_name":"현금",
             "buy_qty":"3","buy_amt":"210000","sll_qty":"3","sll_amt":"210300",
             "fee":"30","tl_tax":"410","hldg_qty":"0","rlzt_pfls":"-140.00"}],
             "output2":{"buyqty_smtl":"3","buy_tr_amt_smtl":"210000","buy_fee_smtl":"10","buy_tax_smtl":"0",
             "sll_qty_smtl":"3","sll_tr_amt_smtl":"210300","sll_fee_smtl":"20","sll_tltx_smtl":"410",
             "buy_excc_amt_smtl":"210010","sll_excc_amt_smtl":"209870","tot_fee":"30","tot_tltx":"410",
             "tot_rlzt_pfls":"-140.00"}}
            """.formatted(date);

    private void addBuy() {
        db.update("""
                INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,quantity,
                    limit_price,estimated_price,state,broker_branch,broker_order_no)
                VALUES (?,?,?,?,?,'0001A0','BUY',3,70000,70000,'FILLED','00012','0000000006')
                """, purchase, owner, account, UUID.randomUUID(), day);
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state)
                VALUES (?,3,0,0,0,'FILLED')
                """, purchase);
    }

    private ResultActions both(UUID target, String summary, String expected) throws Exception {
        kis.reset();
        kis.reply("{\"rt_cd\":\"0\",\"output1\":[" + order + "," + buy + "]}");
        kis.reply(summary);
        var result = mvc.perform(get(path.replace(id.toString(),target.toString())).session(login(owner,true)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value(expected))
                .andExpect(jsonPath("$.data.orderId").value(target.toString()))
                .andExpect(jsonPath("$.data.roundTrip.buy.branch").doesNotExist());
        assertEquals(2, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(req -> req.startsWith("GET ")));
        return result;
    }

    @Test void exactPairRetainsOrderFieldsAndComparesSignedNetOnEitherEndpoint() throws Exception {
        addBuy();
        both(purchase,pair,"MATCHED")
                .andExpect(jsonPath("$.data.matchedFeeKrw").value(10))
                .andExpect(jsonPath("$.data.matchedTaxKrw").value(0))
                .andExpect(jsonPath("$.data.cashAmountKrw").value(210010))
                .andExpect(jsonPath("$.data.roundTrip.sell.orderId").value(id.toString()));
        both(id,pair,"MATCHED")
                .andExpect(jsonPath("$.data.matchedFeeKrw").value(20))
                .andExpect(jsonPath("$.data.matchedTaxKrw").value(410))
                .andExpect(jsonPath("$.data.cashAmountKrw").value(209870))
                .andExpect(jsonPath("$.data.roundTrip.buy.orderId").value(purchase.toString()))
                .andExpect(jsonPath("$.data.roundTrip.grossProfitKrw").value(300))
                .andExpect(jsonPath("$.data.roundTrip.netProfitKrw").value(-140))
                .andExpect(jsonPath("$.data.roundTrip.brokerRealizedProfitKrw").value(-140))
                .andExpect(jsonPath("$.data.roundTrip.differenceFromNetKrw").value(0))
                .andExpect(jsonPath("$.data.roundTrip.profitStatus").value("MATCHED_NET"));
        assertEquals(2, db.queryForObject("SELECT count(*) FROM live_executions WHERE order_id IN (?,?)",
                Integer.class, purchase, id));
    }

    @Test void grossDoesNotDeductFeesTwiceAndDivergentProfitRemainsVisible() throws Exception {
        addBuy();
        both(id, pair.replace("-140.00","+300.00"),"MATCHED")
                .andExpect(jsonPath("$.data.roundTrip.profitStatus").value("MATCHED_GROSS"))
                .andExpect(jsonPath("$.data.roundTrip.netProfitKrw").value(-140))
                .andExpect(jsonPath("$.data.roundTrip.differenceFromNetKrw").value(440));
        both(id, pair.replace("-140.00","-139.00"),"MISMATCH")
                .andExpect(jsonPath("$.data.roundTrip.profitStatus").value("MISMATCH"))
                .andExpect(jsonPath("$.data.roundTrip.differenceFromNetKrw").value(1));
        both(id,pair.replace("\"hldg_qty\":\"0\"","\"hldg_qty\":\"2\""),"PARTIAL")
                .andExpect(jsonPath("$.data.roundTrip.profitStatus").value("BASIS_UNCONFIRMED"));
    }

    @Test void missingIsNotZeroAndUnscopedAggregateIsNotApplied() throws Exception {
        addBuy();
        both(id, pair.replace("-140.00",""), "PARTIAL")
                .andExpect(jsonPath("$.data.roundTrip.profitStatus").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.data.roundTrip.netProfitKrw").value(-140));
        both(id, pair.replace("\"sll_fee_smtl\":\"20\"","\"sll_fee_smtl\":null"), "PARTIAL")
                .andExpect(jsonPath("$.data.matchedFeeKrw").doesNotExist())
                .andExpect(jsonPath("$.data.roundTrip.netProfitKrw").doesNotExist())
                .andExpect(jsonPath("$.data.roundTrip.profitStatus").value("INCOMPLETE"));
        both(id, pair.replace("\"buyqty_smtl\":\"3\",",""), "AMBIGUOUS")
                .andExpect(jsonPath("$.data.roundTrip").doesNotExist());
        both(id, pair.replace("209870","209871"), "MISMATCH")
                .andExpect(jsonPath("$.data.matchedFeeKrw").doesNotExist());
    }

    @Test void otherBrokerOrdersWrongIdentityAndConflictingExecutionAmountPreventAttribution() throws Exception {
        addBuy();
        check(order+","+buy+","+buy.replace("0000000006","0000000005"),null,"AMBIGUOUS");
        check(order+","+buy.replace("00012","00013"),null,"MISMATCH");
        check(order,null,"PENDING");
        db.update("""
                INSERT INTO live_execution_notices(order_id,receipt_code,event_type,notice_time,quantity,price)
                VALUES (?,'','FILL','09:59:02',3,69900)
                """,purchase);
        check(order+","+buy,null,"MISMATCH");
    }

    @Test void provisionalZeroDoesNotLeakIntoCashOrNetUntilRechecked() throws Exception {
        check(order, row.replace("\"fee\":\"5\"", "\"fee\":\"0\""), "PENDING")
                .andExpect(jsonPath("$.data.zeroCostReview.pending").value(true))
                .andExpect(jsonPath("$.data.matchedFeeKrw").doesNotExist())
                .andExpect(jsonPath("$.data.cashAmountKrw").doesNotExist());
        check(order, row.replace("\"410\"", "\"0\""), "PENDING")
                .andExpect(jsonPath("$.data.matchedTaxKrw").doesNotExist());
        addBuy();
        String provisional = pair.replace("\"buy_fee_smtl\":\"10\"", "\"buy_fee_smtl\":\"0\"")
                .replace("\"30\"", "\"20\"").replace("210010","210000").replace("-140.00","-130.00");
        both(id, provisional, "PENDING")
                .andExpect(jsonPath("$.data.timing").value("PROVISIONAL"))
                .andExpect(jsonPath("$.data.pendingReason").value("ZERO_COST_REVIEW"))
                .andExpect(jsonPath("$.data.pendingMessage").isNotEmpty())
                .andExpect(jsonPath("$.data.observed.order.taxKrw").value(410))
                .andExpect(jsonPath("$.data.observed.roundTrip.buy.feeKrw").value(0))
                .andExpect(jsonPath("$.data.observed.roundTrip.netProfitKrw").value(-130))
                .andExpect(jsonPath("$.data.observed.roundTrip.brokerRealizedProfitKrw").value(-130))
                .andExpect(jsonPath("$.data.roundTrip").doesNotExist())
                .andExpect(jsonPath("$.data.zeroCostReview.pending").value(true));
        both(id, pair, "MATCHED").andExpect(jsonPath("$.data.roundTrip.netProfitKrw").value(-140));
        both(purchase,pair.replace("\"410\"", "\"0\"").replace("209870","210280"), "PENDING");
    }

    @Test void rechecksZeroFeeWithFreshOrdersProfitAndServerCalendar() throws Exception {
        var tradingDay = day.minusDays(5);
        var fmt = DateTimeFormatter.BASIC_ISO_DATE;
        db.update("UPDATE live_orders SET trading_day=? WHERE id=?", tradingDay, id);
        MockKisConfig.prepareQuotes(quotes, kis);
        String history = order.replace(date, fmt.format(tradingDay)).replace("cnc_cfrm_qty", "cncl_cfrm_qty")
                .replace("\"cncl_yn\":\"N\"", "\"cncl_yn\":\"\"");
        String profit = row.replace(date, fmt.format(tradingDay)).replace("\"fee\":\"5\"", "\"fee\":\"0\"");
        for (boolean available : new boolean[]{false, true}) {
            kis.reset();
            kis.reply("{\"rt_cd\":\"0\",\"output1\":[" + history + "]}");
            kis.reply("{\"rt_cd\":\"0\",\"output1\":[" + profit + "]}");
            kis.reply(available ? """
                    {"rt_cd":"0","output":[{"bass_dt":"%s","sttl_day_yn":"Y"},
                    {"bass_dt":"%s","sttl_day_yn":"N"},{"bass_dt":"%s","sttl_day_yn":"Y"}]}
                    """.formatted(fmt.format(tradingDay.plusDays(1)), fmt.format(tradingDay.plusDays(2)),
                    fmt.format(tradingDay.plusDays(3))) : "{\"rt_cd\":\"0\",\"output\":[]}");
            var result = mvc.perform(get(path).session(login(owner, true))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.observed.order.feeKrw").value(0));
            assertEquals(3, kis.requests.size());
            assertTrue(kis.requests.stream().allMatch(q -> q.startsWith("GET ")));
            assertTrue(kis.requests.getLast().contains("chk-holiday"));
            if (available) {
                result.andExpect(jsonPath("$.data.status").value("MATCHED"))
                        .andExpect(jsonPath("$.data.timing").value("RECHECKED"))
                        .andExpect(jsonPath("$.data.matchedFeeKrw").value(0))
                        .andExpect(jsonPath("$.data.cashAmountKrw").value(209890));
            } else {
                result.andExpect(jsonPath("$.data.status").value("PENDING"))
                        .andExpect(jsonPath("$.data.pendingReason").value("CALENDAR_UNAVAILABLE"))
                        .andExpect(jsonPath("$.data.matchedFeeKrw").doesNotExist());
            }
        }
    }
}
