package com.stock.api.auth;

import com.stock.api.kis.KisOrderQuotes;
import com.stock.api.market.kiwoom.LiveFeedFixture;
import com.stock.api.market.quote.KisQuoteSource;
import java.util.Optional;
import tools.jackson.databind.ObjectMapper;

final class OrderQuoteFixture {
    int priceCalls;
    boolean halted;
    boolean noHistory;
    boolean viUnavailable;
    boolean vi;
    boolean unavailable;
    String session = "20";
    KrxOrderMarket market(LiveFeedFixture feed, ObjectMapper json) {
        var kis = new KisQuoteSource(page -> {
            if (viUnavailable && page.endpoint().name().equals("VI")) throw new IllegalStateException("VI lookup failed");
            if (unavailable) throw new IllegalStateException("KIS unavailable");
            return json.readTree(switch (page.endpoint()) {
                case HOLIDAY -> """
                        {"rt_cd":"0","output":[{"bass_dt":"20261230","opnd_yn":"Y"}]}
                        """;
                case PRICE -> {
                    priceCalls++;
                    yield """
                        {"rt_cd":"0","output":{"stck_shrn_iscd":"010140","stck_prpr":"15950","stck_oprc":"15000",
                        "stck_hgpr":"16000","stck_lwpr":"14500","acml_vol":"10","stck_mxpr":"19000",
                        "stck_llam":"12000","temp_stop_yn":"%s","stck_bsop_date":"20261230"}}
                        """.formatted(halted ? "Y" : "N");
                }
                case VI -> noHistory ? "{\"rt_cd\":\"0\",\"output\":[]}" : """
                        {"rt_cd":"0","output":[{"mksc_shrn_iscd":"010140","bsop_date":"20261230",
                        "cntg_vi_hour":"100000","vi_cncl_hour":"%s","vi_cls_code":"%s"}]}
                        """.formatted(vi ? "000000" : "100002",vi ? "Y" : "N");
                case SESSION -> """
                        {"rt_cd":"0","output1":{"new_mkop_cls_code":"%s","aspr_acpt_hour":"100002"},
                        "output2":{"stck_shrn_iscd":"010140","stck_bsop_date":"20261230"}}
                        """.formatted(session);
                default -> throw new AssertionError(page.endpoint());
            });
        }, LiveFeedFixture.HOURS);
        return new KrxOrderMarket(feed.source(),LiveFeedFixture.HOURS,Optional.of(feed.health()),
                Optional.of(new KisOrderQuotes(kis)));
    }
}
