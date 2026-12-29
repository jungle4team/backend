package com.stock.api.kis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.stock.api.auth.KisAccountResolver;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class KisTradeProfitTest {
    private static final LocalDate DAY = LocalDate.of(2025, 6, 2);
    private static final String PAGE = """
            {"rt_cd":"0","ctx_area_fk100":"fk ","ctx_area_nk100":"page+2","output1":[
            {"trad_dt":"20250602","pdno":"0001A0","trad_dvsn_name":"현금","loan_dt":"00000000",
             "buy_qty":"2","buy_amt":"220000.00","sll_qty":0,"sll_amt":"0","fee":"0","tl_tax":" "}]}
            """;
    private static final String ORDER = """
            {"rt_cd":"0","output1":[
            {"ord_dt":"20250602","ord_tmd":"091000","ord_gno_brno":"00017","odno":"0000000001",
             "sll_buy_dvsn_cd":"02","ord_qty":"2","tot_ccld_qty":"2","rmn_qty":"0","cnc_cfrm_qty":"0",
             "rjct_qty":"0","cncl_yn":"N","ord_unpr":"110000","pdno":"0001A0","tot_ccld_amt":"220000"}]}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final KisAccountResolver accounts = mock(KisAccountResolver.class);
    private MockKisConfig.Stub stub;
    private KisAuthenticatedClient client;

    @BeforeEach void setup() throws Exception {
        var config = new MockKisConfig();
        var vault = config.testVault(json);
        var owner = new KisVault.Owner(7, UUID.randomUUID());
        var keys = new KisCredentials("REAL", "key", "secret", "00123456", "01", "hts");
        when(accounts.requireOwnedAccount(7, 17)).thenReturn(
                new KisAccountResolver.Authorized(owner, vault.seal(owner, keys)));
        stub = config.stub();
        var gateway = config.localGateway(json, stub);
        client = new DefaultKisAuthenticatedClient(accounts, vault, new KisTokenProvider(gateway, vault,
                Clock.systemUTC()), gateway, new KisServerQuotes(gateway, false, "", ""));
        stub.reply(MockKisConfig.TOKEN);
    }

    @AfterEach void close() { stub.close(); }

    private KisTradeProfit read() {
        return client.executeRead(7, 17, new KisReadRequest.TradeProfit(DAY, "0001A0"));
    }

    private void reject() {
        var error = assertThrows(ResponseStatusException.class, this::read);
        assertEquals(HttpStatus.BAD_GATEWAY, error.getStatusCode());
    }

    @Test void usesOwnersReadGrantAndKeepsRowsSeparateAcrossPages() {
        stub.reply(200, PAGE, "F");
        stub.reply(200, """
                {"rt_cd":"0","output1":[
                {"trad_dt":"20250602","pdno":"0001A0","trad_dvsn_name":"신용","loan_dt":"20250501",
                 "buy_qty":"0","buy_amt":0,"sll_qty":"2","sll_amt":"180000","fee":21,"tl_tax":"43"}]}
                """, "E");
        var profit = read();
        assertEquals(DAY, profit.day());
        assertEquals("0001A0", profit.symbol());
        assertEquals(List.of(new KisTradeProfit.Row("현금", 2, 220000, 0, 0, 0L, null, false),
                new KisTradeProfit.Row("신용", 0, 0, 2, 180000, 21L, 43L, true)), profit.rows());
        assertEquals(3, stub.requests.size());
        String first = stub.requests.get(1);
        assertTrue(first.startsWith("GET /uapi/domestic-stock/v1/trading/inquire-period-trade-profit?"));
        for (String param : List.of("CANO=00123456", "ACNT_PRDT_CD=01", "SORT_DVSN=02", "CBLC_DVSN=00",
                "INQR_STRT_DT=20250602", "INQR_END_DT=20250602", "PDNO=0001A0", "TTTC8715R", "Bearer sample-token"))
            assertTrue(first.contains(param), param);
        assertTrue(stub.requests.getLast().contains("CTX_AREA_FK100=fk%20&CTX_AREA_NK100=page%2B2 TTTC8715R N"));
        verify(accounts).requireOwnedAccount(7, 17);
    }

    @Test void emptyMissingAndExplicitZeroAreDistinctEvenWithTotals() {
        stub.reply("{\"rt_cd\":\"0\",\"output1\":[]}");
        assertTrue(read().rows().isEmpty());
        stub.reply(PAGE.replace("\"fee\":\"0\",", "").replace("\"tl_tax\":\" \"", "\"tl_tax\":0")
                .replace("]}", "],\"output2\":{\"tot_fee\":\"0\",\"tot_tltx\":\"0\"}}"));
        var row = read().rows().getFirst();
        assertNull(row.feeKrw());
        assertEquals(0L, row.taxKrw());
        stub.reply(PAGE.replace("\"fee\":\"0\"", "\"fee\":null"));
        assertNull(read().rows().getFirst().feeKrw());
    }

    @Test void invalidResponseNeverTurnsIntoAFreeTrade() {
        for (String body : List.of(PAGE.replace("0001A0", "005930"), PAGE.replace("20250602", "20250601"),
                PAGE.replace("\"220000.00\"", "220000.00000000000001"),
                PAGE.replace("220000.00", "0"), PAGE.replace("220000.00", "9999999999999999999999"),
                PAGE.replace("\"fee\":\"0\"", "\"fee\":\"-1\""), PAGE.replace("\"fee\":\"0\"", "\"fee\":0.5"),
                PAGE.replace("\"tl_tax\":\" \"", "\"tl_tax\":false"), PAGE.replace("\"fee\":", "\"fee\":2,\"fee\":"),
                PAGE.replace("]}", "],\"output2\":{\"tot_fee\":\"123\"}}"), "{\"rt_cd\":\"0\"}")) {
            stub.reply(body);
            reject();
        }
    }

    @Test void signedProfitAndDirectionalSumsRequireExactKrw() {
        String summary = """
                {"buyqty_smtl":"2","buy_tr_amt_smtl":"220000","sll_qty_smtl":"0","sll_tr_amt_smtl":"0",
                 "buy_fee_smtl":"0","sll_fee_smtl":"0","tot_rlzt_pfls":"-17.00"}
                """;
        String body = PAGE.replace("]}", "],\"output2\":[" + summary + "]}");
        stub.reply(body);
        var result = read();
        assertEquals(-17L, result.totals().realizedProfitKrw());
        assertEquals(0L, result.totals().buy().feeKrw());
        assertNull(result.totals().buy().taxKrw());
        for (var invalid : List.of(body.replace("-17.00","0.10"), body.replace("-17.00","-9223372036854775809"),
                body.replace("\"buy_fee_smtl\":\"0\"","\"buy_fee_smtl\":\"1\""),
                body.replace("\"buyqty_smtl\":\"2\"","\"buyqty_smtl\":\"3\""),
                body.replace("\"tl_tax\":", "\"rlzt_pfls\":0,\"tl_tax\":"))) {
            stub.reply(invalid);
            reject();
        }
    }

    @Test void malformedRepeatedAndUnknownContinuationsFailTheEntireRead() {
        stub.reply(200, PAGE.replace("page+2", " "), "M");
        reject();
        stub.reply(200, PAGE, "F");
        stub.reply(200, PAGE, "M");
        reject();
        stub.reply(200, PAGE, "M");
        stub.reply("{\"rt_cd\":\"0\",\"output1\":[]}");
        reject();
        stub.reply(200, PAGE, "Z");
        reject();
        stub.reply(200, PAGE, "M");
        stub.reply(PAGE.replace("0001A0", "005930"));
        reject();
    }

    @Test void rejectsBadScopeBeforeBrokerCall() {
        assertThrows(IllegalArgumentException.class, () -> new KisReadRequest.TradeProfit(DAY, "005930&"));
        assertThrows(IllegalArgumentException.class, () -> new KisReadRequest.TradeProfit(null, "0001A0"));
        assertThrows(IllegalArgumentException.class, () -> new KisReadRequest.DailyOrders(LocalDate.MAX));
        when(accounts.requireOwnedAccount(8, 17)).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));
        assertThrows(ResponseStatusException.class, () ->
                client.executeRead(8, 17, new KisReadRequest.TradeProfit(DAY, "0001A0")));
        assertTrue(stub.requests.isEmpty());
    }

    @Test void dailyOrdersExposeValidatedBranchOnlyToInternalReconciliation() {
        var request = new KisReadRequest.DailyOrders(DAY);
        stub.reply(ORDER);
        var entry = client.executeRead(7, 17, request).orders().getFirst();
        assertEquals("00017", entry.branch());
        assertFalse(json.valueToTree(entry).has("branch"));
        assertTrue(stub.requests.getLast().contains("INQR_STRT_DT=20250602&INQR_END_DT=20250602"));
        for (String branch : List.of("00000", "1234", "")) {
            stub.reply(ORDER.replace("00017", branch));
            assertNull(client.executeRead(7, 17, request).orders().getFirst().branch());
        }
        stub.reply(200, ORDER.replace("\"output1\"", "\"ctx_area_fk100\":\"\",\"ctx_area_nk100\":\"2\",\"output1\""), "M");
        stub.reply(ORDER.replace("00017", "00018"));
        assertThrows(ResponseStatusException.class, () -> client.executeRead(7, 17, request));
    }
}
