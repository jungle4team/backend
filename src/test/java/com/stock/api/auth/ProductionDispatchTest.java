package com.stock.api.auth;

import com.stock.api.kis.KisOrderChannels;
import com.stock.api.kis.MockKisConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@org.springframework.test.annotation.DirtiesContext
@ActiveProfiles({"prod", "google"})
@Import({MockKisConfig.class, LiveTradingRulesTest.LocalChannels.class})
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "KIS_WEBSOCKET_URI=wss://quotes.example.test/kis",
        "MARKET_PROVIDER=kis", "MARKET_SERVER_SHARING_ENABLED=true", "MARKET_SERVER_APP_KEY=market-key", "MARKET_SERVER_APP_SECRET=market-secret",
        "MARKET_COLLECTOR_KEY_SHA256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "ORDERS_LIVE_ENABLED=true", "orders.live.recovery-initial-delay=3600000", "stock.master.enabled=false"
})
class ProductionDispatchTest {
    @Test void proactiveRefreshDefaultsToEnabled(@Autowired ApplicationContext context) {
        assertNotNull(context.getBean(KisRefreshJob.class));
    }

    @Test @Transactional void explicitSwitchStillRequiresLoginCsrfAndAccount(
            @Autowired MockMvc mvc, @Autowired JdbcTemplate db, @Autowired MockKisConfig.Stub kis,
            @Autowired LiveOrderController controller, @Autowired LiveOrderController.Server server,
            @Autowired KisOrderChannels channels, @Autowired LiveExecutionRecovery recovery) throws Exception {
        assertSame(channels, server.channels());
        assertTrue(server.dispatchEnabled());
        long user = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(user, true));
        var path = "/api/accounts/1/live-orders/drafts";
        mvc.perform(post(path)).andExpect(status().isUnauthorized());
        mvc.perform(post(path).session(session)).andExpect(status().isForbidden());
        mvc.perform(get("/api/trading/status").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.orderEnabled").value(false))
                .andExpect(jsonPath("$.data.reason").value("ACCOUNT_REQUIRED"));
        assertTrue(kis.requests.isEmpty());
    }

    @Test @Transactional void drainBlocksBothEntryPointsAndLeavesRecoveryAndLivenessAvailable(
            @Autowired ApplicationContext context, @Autowired MockMvc mvc, @Autowired JdbcTemplate db,
            @Autowired MockKisConfig.Stub kis) throws Exception {
        long user = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var session = new MockHttpSession();
        var member = new AccountSession(user, true);
        session.setAttribute(AccountSession.ATTRIBUTE, member);
        var path = "/api/accounts/1/live-orders/";
        var id = java.util.UUID.randomUUID();
        mvc.perform(get("/api/health/ready")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("READY"));
        AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
        try {
            mvc.perform(get("/api/health/ready")).andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.data.status").value("NOT_READY"));
            mvc.perform(get("/api/health/live")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("ok"));
            mvc.perform(get("/api/trading/status").session(session)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.orderEnabled").value(false));
            var terms = """
                    {"clientOrderId":"%s","tradingDay":"2026-12-30","kind":"LIMIT","symbol":"0001A0",
                     "side":"SELL","quantity":1,"limitPrice":70000}
                    """.formatted(id);
            for (var op : java.util.List.of("drafts", id + "/submit")) {
                var body = op.equals("drafts") ? terms : """
                        {"review":{"id":"%s","accountId":1,"terms":%s,"riskPrice":70000,
                         "expiresAt":"2026-12-30T01:00:00Z"},"confirmed":true}
                        """.formatted(id, terms);
                mvc.perform(post(path + op).session(session).header("X-CSRF-TOKEN", member.csrfToken())
                                .contentType("application/json").content(body))
                        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("ORDER_DRAINING"));
            }
            mvc.perform(post(path + id + "/recover").session(session).header("X-CSRF-TOKEN", member.csrfToken()))
                    .andExpect(status().isNotFound());
            assertTrue(kis.requests.isEmpty());
        } finally {
            AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
        }
    }
}
