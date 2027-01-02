package com.stock.api.auth;

import com.stock.api.kis.MockKisConfig;
import com.stock.api.market.kiwoom.LiveFeedFixture;
import com.stock.api.market.model.MarketKey;
import com.stock.api.order.guard.OrderBlock;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.time.*;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.market.kiwoom.LiveFeedFixture.*;
import static org.junit.jupiter.api.Assertions.*;

@org.springframework.test.annotation.DirtiesContext
@ActiveProfiles({"prod","google"})
@Import({MockKisConfig.class,LiveTradingRulesTest.LocalChannels.class})
@SpringBootTest(properties={
        "TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture","GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "KIS_WEBSOCKET_URI=wss://private.example.test/kis","MARKET_PROVIDER=kiwoom",
        "MARKET_COLLECTOR_ENABLED=true","MARKET_SERVER_SHARING_ENABLED=true",
        "market.collector.id=fixture","market.collector.token=xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx",
        "market.collector.live-token=yyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyy",
        "MARKET_SERVER_APP_KEY=order-only","MARKET_SERVER_APP_SECRET=fixture-secret",
        "MARKET_COLLECTOR_KEY_SHA256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "ORDERS_LIVE_ENABLED=true","orders.live.recovery-initial-delay=3600000"})
@Transactional
class ProductionKiwoomOrdersTest {
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @Autowired MockKisConfig.Stub kis;
    @Autowired LiveOrderController.Server configured;
    @Autowired KrxOrderMarket wired;
    private final AccountSession login = new AccountSession(38,true);
    private final BrokerAccount account = new BrokerAccount(1);
    private final LiveOrderController.Server server = new LiveOrderController.Server(new LiveOrderController.Rules() {
        public boolean locked(long user,BrokerAccount target) { return false; }
        public LiveOrderController.Limits limits(long user,BrokerAccount target,MarketKey key,long price) {
            return new LiveOrderController.Limits(true,10,4);
        }
    },CLOCK,Duration.ofSeconds(3),null);

    @Test void explicitDispatchSwitchAloneCannotAuthorizeTrades() {
        assertTrue(configured.dispatchEnabled());
        assertInstanceOf(com.stock.api.market.quote.KisQuoteSource.class,wired.source());
        assertTrue(((LiveTradingRules)configured.rules()).krxOnly());
        assertThrows(OrderBlock.class,()->wired.forSession(login).validateManualDraft(KEY,15900,CLOCK));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void staleObservationDoesNotMeanInactive() throws Exception {
        try (var feed = new LiveFeedFixture(db,tx,json)) {
            feed.backfill();
            feed.tail(true,false,false,3,"3");
            var status=feed.source().bind(KEY.symbol(),KEY.venue(),CLOCK).viStatus();
            assertNull(status.active());
            assertNull(status.risk().halted());
            assertNotNull(status.risk().observedAt());
            assertEquals("RISK_STALE",status.risk().reason());
        }
    }

    @Test void generationAndLoginBoundChecksApplyToLimitsMarketChangesAndCancel() throws Exception {
        var feed = new LiveFeedFixture(db,tx,json);
        var kisPrices = new OrderQuoteFixture();
        var market = kisPrices.market(feed,json).forSession(login);
        feed.backfill();
        assertThrows(OrderBlock.class,()->market.validateManualDraft(KEY,15900,CLOCK));
        feed.tail(true,false,false,0,"3");
        assertThrows(OrderBlock.class,()->market.validateManualDraft(KEY,15900,CLOCK));
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE,login);
        var member = new AccountMarketHandshake.Member(session,login,null);
        var chart = feed.access().authorize(member).orElseThrow().openChart().apply(KEY);
        assertTrue(feed.health().selectedBook(login,KEY).isPresent());
        var noGrant = new KrxOrderMarket(feed.source(),HOURS,Optional.of(feed.health())).forSession(login);
        assertThrows(OrderBlock.class, () -> noGrant.prepare(38, account, KEY, 15900, server));
        var other = market.forSession(new AccountSession(38,true));
        assertThrows(OrderBlock.class,()->other.validateManualDraft(KEY,15900,CLOCK));
        market.validateManualDraft(KEY,15900,CLOCK);
        assertThrows(KrxOrderMarket.ManualBlocked.class,()->market.validateManualDraft(KEY,21000,CLOCK));
        assertThrows(KrxOrderMarket.ManualBlocked.class,()->market.validateManualDraft(KEY,15901,CLOCK));
        assertThrows(OrderBlock.class,()->market.validateManualDraft(
                new MarketKey(KEY.symbol(),MarketKey.Venue.NXT,KEY.tradingDay()),15900,CLOCK));
        var limit = market.prepare(38,account,KEY,15900,server);
        var change = market.prepareChange(38,account,KEY,15900,server);
        var cash = market.prepareMarketPrice(38,account,KEY,server);
        assertEquals(15950,limit.get().lastPrice());
        assertEquals(19000,cash.get().maxPrice());
        assertEquals(12000,change.get().minPrice());
        var quotes=feed.source().bind(KEY.symbol(),KEY.venue(),CLOCK);
        assertEquals(Boolean.FALSE,quotes.viStatus().active());
        assertNull(quotes.viStatus().risk().reason());
        feed.tail(false,false,true,0,"3");
        assertEquals(Boolean.TRUE,quotes.viStatus().active());
        assertEquals("VI_ACTIVE",quotes.viStatus().risk().reason());
        // Public chart observations are not the order quote. Fail closed on KIS failures.
        assertEquals(15950,market.prepare(38,account,KEY,15900,server).get().lastPrice());
        kisPrices.vi=true;
        assertEquals(KrxOrderMarket.ViBlock.ACTIVE,assertThrows(KrxOrderMarket.InterruptedMarket.class,
                ()->market.prepare(38,account,KEY,15900,server)).reason);
        kisPrices.vi=false;
        kisPrices.noHistory=true;
        assertTrue(market.prepare(38,account,KEY,15900,server).get().allowed());
        assertTrue(market.prepareChange(38,account,KEY,15900,server).get().allowed());
        assertEquals(KrxOrderMarket.ViBlock.NO_HISTORY,assertThrows(KrxOrderMarket.InterruptedMarket.class,
                ()->market.prepareMarketPrice(38,account,KEY,server)).reason);
        kisPrices.viUnavailable=true;
        assertEquals(KrxOrderMarket.ViBlock.UNCONFIRMED,assertThrows(KrxOrderMarket.InterruptedMarket.class,
                ()->market.prepare(38,account,KEY,15900,server)).reason);
        kisPrices.viUnavailable=false;
        kisPrices.noHistory=false;
        kisPrices.halted=true;
        assertThrows(IllegalStateException.class,()->market.prepareChange(38,account,KEY,15900,server));
        kisPrices.halted=false;
        kisPrices.unavailable=true;
        assertThrows(IllegalStateException.class,()->market.prepareMarketPrice(38,account,KEY,server));
        kisPrices.unavailable=false;
        int calls=kisPrices.priceCalls;
        limit.get();
        assertEquals(calls,kisPrices.priceCalls);
        chart.close();
        assertThrows(OrderBlock.class,limit::get);
        var cancel = market.prepareCancellation(KEY,CLOCK);
        assertEquals(KEY,cancel.get().key());
        kisPrices.session="30";
        assertThrows(OrderBlock.class,()->market.prepareCancellation(KEY,CLOCK));
        feed.disconnect();
        assertTrue(kis.requests.isEmpty());
    }
}
