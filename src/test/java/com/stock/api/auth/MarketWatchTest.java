package com.stock.api.auth;

import com.stock.api.alert.*;
import com.stock.api.kis.MockKisConfig;
import com.stock.api.market.model.*;
import java.time.*;
import java.util.List;
import java.util.concurrent.TimeUnit;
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
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles({"prod","google"})
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(properties={"TERMS_VERSION=market-test-v1","GOOGLE_CLIENT_ID=fixture","GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google","MARKET_EXECUTIONS_ENABLED=false",
        "MARKET_COLLECTOR_ENABLED=false","ORDERS_LIVE_ENABLED=false","orders.live.recovery-initial-delay=3600000"})
class MarketWatchTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired MarketAlertEngine engine;
    @Autowired MarketWatchStore store;
    long owner,other,stock;
    MockHttpSession session,foreign;
    static final String RULES="/api/price-alerts", BOX="/api/notifications";
    static final String ALL="""
            {"scope":"WATCHLIST","venue":"KRX","condition":"AT_OR_ABOVE","targetPrice":170000}
            """;
    private long user() {
        return db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id",Long.class);
    }
    private MockHttpSession login(long id) {
        var s=new MockHttpSession();
        s.setAttribute(AccountSession.ATTRIBUTE,new AccountSession(id,true));
        return s;
    }
    private MockHttpServletRequestBuilder with(MockHttpServletRequestBuilder req,MockHttpSession s) {
        return req.session(s).header("X-CSRF-TOKEN",((AccountSession)s.getAttribute(AccountSession.ATTRIBUTE)).csrfToken());
    }
    @BeforeEach void init() {
        owner=user(); other=user();
        session=login(owner); foreign=login(other);
        stock=db.queryForObject("""
              INSERT INTO stocks(market,symbol,name,isin,stock_type)
              VALUES ('KOSPI','W00001','감시테스트','KR7W00001003','COMMON')
              ON CONFLICT(market,symbol) DO UPDATE SET is_active=true RETURNING id
              """,Long.class);
    }
    @AfterEach void clean() {
        engine.onFrame(MarketAlertEngine.Frame.offline());
        db.update("DELETE FROM watchlists WHERE user_id IN (?,?)",owner,other);
        db.update("DELETE FROM stocks WHERE id=? AND symbol='W00001'",stock);
        db.update("DELETE FROM users WHERE id IN (?,?)",owner,other);
    }
    @Test void loginConsentCsrfValidationAndNoBrokerAccount() throws Exception {
        mvc.perform(get(RULES)).andExpect(status().isUnauthorized());
        mvc.perform(get(BOX+"/stream")).andExpect(status().isUnauthorized());
        mvc.perform(post(RULES).session(session).contentType("application/json").content(ALL)).andExpect(status().isForbidden());
        mvc.perform(with(post(RULES),session).contentType("application/json").content(ALL.replace("WATCHLIST","SYMBOL")))
                .andExpect(status().isBadRequest());
        mvc.perform(with(post(RULES),session).contentType("application/json").content(ALL))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.cooldownSeconds").value(300))
                .andExpect(jsonPath("$.data.scope").value("WATCHLIST"));
        var id=store.list(owner).getFirst().id();
        mvc.perform(with(delete(RULES+"/"+id),foreign)).andExpect(status().isNotFound());
        mvc.perform(with(post(RULES+"/"+id+"/PAUSE"),session)).andExpect(jsonPath("$.data.status").value("PAUSED"));
        mvc.perform(with(post(RULES+"/"+id+"/RESUME"),session)).andExpect(jsonPath("$.data.status").value("ACTIVE"));
        mvc.perform(with(delete(RULES+"/"+id),session)).andExpect(status().isNoContent());
        mvc.perform(get(RULES).session(session)).andExpect(jsonPath("$.data.length()").value(0));
    }

    private void print(long generation,long quantity) {
        Instant now=Instant.now();
        var time=now.atZone(ZoneId.of("Asia/Seoul"));
        var trade=new TradeTick("W00001",time.toLocalDate(),time.toLocalTime().withNano(0),176500,quantity,quantity,
                0,"3",null,null,"KRX",MarketPhase.REGULAR,null,null);
        engine.onFrame(new MarketAlertEngine.Frame(generation,now,List.of(new MarketAlertEngine.Print(trade,now))));
    }
    @Test void followsMembershipAndCoalescesOverlappingRulesAndReplaysSse() throws Exception {
        mvc.perform(with(post(RULES),session).contentType("application/json").content(ALL)).andExpect(status().isOk());
        mvc.perform(with(post(RULES),foreign).contentType("application/json").content(ALL)).andExpect(status().isOk());
        mvc.perform(with(put("/api/watchlists/"+stock),session)).andExpect(status().isNoContent());
        mvc.perform(with(put("/api/watchlists/"+stock),foreign)).andExpect(status().isNoContent());
        mvc.perform(with(delete("/api/watchlists/"+stock),foreign)).andExpect(status().isNoContent());
        mvc.perform(with(post(RULES),session).contentType("application/json")
                .content(ALL.replace("\"scope\":\"WATCHLIST\"","\"symbol\":\"W00001\"")))
                .andExpect(jsonPath("$.data.scope").value("SYMBOL"));
        print(11,1);
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
        while(store.inbox(owner,null).isEmpty() && System.nanoTime()<until) Thread.sleep(30);
        var hits=store.inbox(owner,null);
        assertEquals(1,hits.size());
        assertEquals(2,hits.getFirst().alertIds().size());
        assertTrue(store.inbox(other,null).isEmpty());
        var id=hits.getFirst().id();
        mvc.perform(with(post(BOX+"/"+id+"/read"),foreign)).andExpect(status().isNotFound());
        mvc.perform(with(post(BOX+"/"+id+"/read"),session)).andExpect(jsonPath("$.data.readAt").exists());
        var result=mvc.perform(get(BOX+"/stream?after="+id).header("Last-Event-ID","0").session(session))
                .andExpect(request().asyncStarted()).andReturn();
        until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(!result.getResponse().getContentAsString().contains("W00001") && System.nanoTime()<until) Thread.sleep(20);
        var payload=result.getResponse().getContentAsString();
        assertTrue(payload.contains("event:market-alert") && payload.contains("id:"+id) && payload.contains("W00001"),payload);
        session.invalidate();
    }
}
