package com.stock.api.auth;

import com.stock.api.kis.KisServerQuotes;
import com.stock.api.kis.MockKisConfig;
import com.stock.api.market.kiwoom.KiwoomCollector;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.quote.KisQuoteSource;
import com.stock.api.market.quote.MarketQuoteSource;
import com.stock.api.market.quote.QuoteClientProvider;
import com.stock.api.market.quote.QuoteController.Price;
import com.stock.api.market.web.MarketAccess;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import static com.stock.api.market.model.MarketKey.Venue.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@org.springframework.test.annotation.DirtiesContext
@ActiveProfiles({"prod", "google"})
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "KIS_WEBSOCKET_URI=wss://private.example.test/kis",
        "MARKET_COLLECTOR_ENABLED=true", "MARKET_SERVER_SHARING_ENABLED=true",
        "orders.live.recovery-initial-delay=3600000"
})
class ProductionKiwoomTest extends ProductionAccountScenarios {
    @MockitoBean KiwoomCollector collector;

    @Test @Transactional void outageLeavesAccountsAvailableAndNeverUsesKisForQuotes() throws Exception {
        kis.reset();
        assertTrue(context.getBeansOfType(KisServerQuotes.class).isEmpty());
        assertTrue(context.getBeansOfType(KisQuoteSource.class).isEmpty());
        assertFalse(context.containsBean("stockMasterJob"));
        assertFalse(context.containsBean("assetSnapshotJob"));
        var url = "/api/stocks/005930/quotes?venue=";
        mvc.perform(get(url + "KRX")).andExpect(status().isUnauthorized());
        verifyNoInteractions(collector);
        var owner = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var session = new MockHttpSession();
        var login = new AccountSession(owner, true);
        session.setAttribute(AccountSession.ATTRIBUTE, login);
        var member = new AccountMarketHandshake.Member(session, login, null);
        var access = context.getBean(MarketAccess.class);
        mvc.perform(get("/api/health/live")).andExpect(status().isOk());
        mvc.perform(get("/api/health/ready")).andExpect(status().isOk());
        mvc.perform(get("/api/health/market")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.data.provider").value("KIWOOM"))
                .andExpect(jsonPath("$.data.feed.state").value("DISCONNECTED"));
        mvc.perform(get(url + "KRX").session(session)).andExpect(status().isServiceUnavailable());
        assertTrue(access.authorize(member).isEmpty());
        var now = Instant.now();
        var day = LocalDate.now(ZoneId.of("Asia/Seoul"));
        when(collector.status()).thenReturn(new KiwoomCollector.Status(7, day,
                KiwoomCollector.Phase.STREAMING, now, now, now));
        QuoteClientProvider.Client client = () -> Price.currentOnly("005930", KRX, java.math.BigDecimal.valueOf(71000));
        when(collector.krx(eq(7L), eq("005930"), any())).thenReturn(client);
        mvc.perform(get("/api/health/market")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.feed.state").value("READY"));
        mvc.perform(get(url + "KRX").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.price").value(71000));
        for (var venue : Set.of("NXT", "INTEGRATED"))
            mvc.perform(get(url + venue).session(session)).andExpect(status().isServiceUnavailable());
        var scope = access.authorize(member).orElseThrow();
        assertEquals(Set.of(KRX), scope.venues());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> scope.openChart().apply(new MarketKey("005930", NXT, day)));
        assertTrue(scope.authorized().getAsBoolean());
        when(collector.status()).thenReturn(new KiwoomCollector.Status(7, day,
                KiwoomCollector.Phase.STREAMING, now, now, now.minusSeconds(30)));
        mvc.perform(get("/api/health/market")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.data.feed.state").value("STALE"));
        mvc.perform(get(url + "KRX").session(session)).andExpect(status().isServiceUnavailable());
        assertFalse(scope.authorized().getAsBoolean());
        when(collector.status()).thenReturn(new KiwoomCollector.Status(8, day,
                KiwoomCollector.Phase.STREAMING, now, now, now));
        assertFalse(scope.authorized().getAsBoolean());
        session.invalidate();
        assertTrue(access.authorize(member).isEmpty());
        assertTrue(kis.requests.isEmpty());
    }
    @Test @Transactional void memberQuotesShareAuthorizedFeedAndKeepUnavailableRows() throws Exception {
        kis.reset();
        String watch = "/api/watchlists/quotes";
        String agent = "/api/stocks/010140/market-context";
        mvc.perform(get(watch)).andExpect(status().isUnauthorized());
        mvc.perform(get(agent)).andExpect(status().isUnauthorized());
        var owner = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var other = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner,true));
        for (String code : java.util.List.of("000660", "123456", "005930", "010140")) {
            var id = db.queryForObject("""
                    INSERT INTO stocks(market,symbol,isin,name,stock_type,is_active)
                    VALUES ('KOSPI',?,'KR7000000000','test','COMMON',?) RETURNING id
                    """, Long.class,code,!code.equals("123456"));
            db.update("INSERT INTO watchlists(user_id,stock_id) VALUES (?,?)",code.equals("000660") ? other : owner,id);
        }
        mvc.perform(get(watch).session(session).param("limit","51")).andExpect(status().isBadRequest());
        mvc.perform(get(watch).session(session).param("offset","-1")).andExpect(status().isBadRequest());
        verifyNoInteractions(collector);
        var now = java.time.OffsetDateTime.now(ZoneId.of("Asia/Seoul"));
        var day = now.toLocalDate();
        when(collector.status()).thenReturn(new KiwoomCollector.Status(7, day, KiwoomCollector.Phase.STREAMING,
                now.toInstant(),now.toInstant(),now.toInstant()));
        QuoteClientProvider.Client client = () -> new Price("010140", KRX,
                com.stock.api.market.quote.QuoteController.Basis.ORIGINAL,day,15890,null,null,null,42L,now,
                null,null,null,null,null,null,new java.math.BigDecimal("-0.69"),null,null,null,null,null,null,null);
        when(collector.krx(eq(7L),eq("010140"),any())).thenReturn(client);
        mvc.perform(get(watch).session(session).param("userId",other.toString()).param("limit","1"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.data.hasMore").value(true)).andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].symbol").value("010140"))
                .andExpect(jsonPath("$.data.items[0].price").value(15890))
                .andExpect(jsonPath("$.data.items[0].changePercent").value(-0.69))
                .andExpect(jsonPath("$.data.items[0].volume").value(42));
        verify(collector,never()).krx(anyLong(),eq("005930"),any());
        mvc.perform(get(watch).session(session).param("offset","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.hasMore").value(false))
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.items[0].status").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.data.items[1].status").value("INACTIVE"));
        verify(collector,never()).krx(anyLong(),eq("000660"),any());
        verify(collector,never()).krx(anyLong(),eq("123456"),any());
        mvc.perform(get(agent).session(session)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.data.status").value("AVAILABLE"))
                .andExpect(jsonPath("$.data.price").value(15890)).andExpect(jsonPath("$.data.asOf").exists());
        mvc.perform(get(agent).session(session).param("date",day.toString())).andExpect(status().isBadRequest());
        assertTrue(kis.requests.isEmpty());
    }

    @Test void screeningQuoteUsesOnlyCurrentCollectorFeed() {
        kis.reset();
        var now = java.time.OffsetDateTime.now(ZoneId.of("Asia/Seoul"));
        var day = now.toLocalDate();
        when(collector.status()).thenReturn(new KiwoomCollector.Status(7,day,KiwoomCollector.Phase.STREAMING,
                now.toInstant(),now.toInstant(),now.toInstant()));
        var client = mock(QuoteClientProvider.Client.class);
        when(collector.krx(eq(7L),eq("005930"),any())).thenReturn(client);
        var p = new Price("005930",KRX,com.stock.api.market.quote.QuoteController.Basis.ORIGINAL,day,
                73500,null,null,null,42L,now,null,null,null,null,null,null,new java.math.BigDecimal("1.20"),
                460000000000000L,null,null,null,null,null,null);
        when(client.screeningQuote()).thenReturn(new QuoteClientProvider.ScreeningQuote(p,32_000_000_000L,now.toInstant()));
        var bound = context.getBean(MarketQuoteSource.class).bind("005930", KRX, java.time.Clock.systemUTC());
        var quote = bound.screeningQuote();
        assertEquals(p, quote.price());
        assertEquals(32_000_000_000L, quote.tradingValueKrw());
        when(collector.status()).thenReturn(new KiwoomCollector.Status(8,day,KiwoomCollector.Phase.STREAMING,
                now.toInstant(),now.toInstant(),now.toInstant()));
        assertThrows(org.springframework.web.server.ResponseStatusException.class, bound::screeningQuote);
        assertTrue(kis.requests.isEmpty());
    }
}
