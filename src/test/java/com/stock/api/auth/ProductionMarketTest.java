package com.stock.api.auth;

import com.stock.api.kis.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@org.springframework.test.annotation.DirtiesContext
@ActiveProfiles({"prod", "google"})
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "KIS_WEBSOCKET_URI=wss://quotes.example.test/kis",
        "MARKET_PROVIDER=kis", "MARKET_SERVER_SHARING_ENABLED=true", "MARKET_SERVER_APP_KEY=market-key", "MARKET_SERVER_APP_SECRET=market-secret",
        "MARKET_COLLECTOR_KEY_SHA256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "orders.live.recovery-initial-delay=3600000", "stock.master.enabled=false"
})
class ProductionMarketTest extends ProductionAccountScenarios {
    @Autowired jakarta.persistence.EntityManager entities;

    @Test void kisDoesNotOpenSocketForProbe() throws Exception {
        mvc.perform(get("/api/health/market")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.provider").value("KIS"))
                .andExpect(jsonPath("$.data.feed.state").value("IDLE"));
    }

    @Test @Transactional void authenticatedQuoteAndChartUseOnlyServerGrant(@Autowired KisServerQuotes quotes) throws Exception {
        long owner = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, true));
        var root = "/api/stocks/005930/";
        mvc.perform(get(root + "quotes?venue=KRX")).andExpect(status().isUnauthorized());
        MockKisConfig.prepareQuotes(quotes, kis);
        kis.reply("""
                {"rt_cd":"0","output":{"stck_shrn_iscd":"005930","stck_prpr":"123","stck_oprc":"120",
                "stck_hgpr":"124","stck_lwpr":"118","acml_vol":"3000000000"}}
                """);
        mvc.perform(get(root + "quotes?venue=KRX").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.price").value(123));
        kis.reply("""
                {"rt_cd":"0","output2":[{"stck_bsop_date":"20240102","stck_oprc":"110","stck_hgpr":"130",
                "stck_lwpr":"105","stck_clpr":"123","acml_vol":"12345"}]}
                """);
        mvc.perform(get(root + "candles?venue=KRX&period=DAILY&basis=ADJUSTED&from=2024-01-02&to=2024-01-02")
                .session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.data.candles[0].close").value(123));
        mvc.perform(get("/api/watchlists/quotes?limit=6").session(session)).andExpect(status().isBadRequest());
        var stock = db.queryForObject("""
                INSERT INTO stocks(market, symbol, isin, name, stock_type)
                VALUES ('KOSPI','005930','KR7000000000','test','COMMON') RETURNING id
                """, Long.class);
        db.update("INSERT INTO watchlists(user_id,stock_id) VALUES (?,?)", owner, stock);
        kis.reply("""
                {"rt_cd":"0","output":{"stck_shrn_iscd":"005930","stck_prpr":"123","stck_oprc":"120",
                "stck_hgpr":"124","stck_lwpr":"118","acml_vol":"3000000000","prdy_ctrt":"2.50","stck_bsop_date":"%s"}}
                """.formatted(java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"))
                        .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)));
        mvc.perform(get("/api/watchlists/quotes?venue=KRX").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].price").value(123))
                .andExpect(jsonPath("$.data.items[0].changePercent").value(2.5))
                .andExpect(jsonPath("$.data.items[0].volume").value(3000000000L));
        kis.reply("""
                {"rt_cd":"0","output2":[{"stck_bsop_date":"20240102","stck_oprc":"110","stck_hgpr":"130",
                "stck_lwpr":"105","stck_clpr":"123","acml_vol":"12345"}]}
                """);
        mvc.perform(get(root + "market-context?date=2024-01-02&basis=ADJUSTED").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.price").value(123))
                .andExpect(jsonPath("$.data.kind").value("CLOSE")).andExpect(jsonPath("$.data.basis").value("ADJUSTED"));
        db.update("UPDATE users SET status='WITHDRAWN' WHERE id=?", owner);
        entities.clear(); // Simulate the next HTTP request after an independent JDBC update.
        mvc.perform(get(root + "quotes?venue=KRX").session(session)).andExpect(status().isUnauthorized());
        assertEquals(4, kis.requests.size());
        assertTrue(kis.requests.stream().allMatch(request -> request.contains("Bearer market-token")));
    }
}
