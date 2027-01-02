package com.stock.api.auth;

import com.stock.api.kis.KisOrderChannels;
import com.stock.api.kis.KisTokenProvider;
import com.stock.api.kis.KisVault;
import com.stock.api.kis.MockKisConfig;
import com.stock.api.market.model.MarketKey;
import com.stock.api.order.guard.LiveOrderGuard.Mode;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("local")
@Import({MockKisConfig.class, LiveTradingRulesTest.LocalChannels.class})
@SpringBootTest(properties = {"orders.live.enabled=true","orders.live.max-age=2s"})
class LiveTradingRulesTest {
    @TestConfiguration(proxyBeanMethods = false)
    static class LocalChannels {
        @Bean @Primary
        KisOrderChannels localChannels(MockKisConfig.Stub kis, KisAccountResolver accounts, KisVault vault,
                                       KisTokenProvider tokens, ObjectMapper json) {
            return kis.channels(accounts, vault, tokens, json, Clock.systemUTC());
        }
    }

    @Autowired JdbcTemplate db;
    @Autowired LiveOrderController.Server server;
    @Autowired KisOrderChannels channels;
    @Autowired MockKisConfig.Stub kis;

    @Test @Transactional void liveWiringGrantsNothingUntilServerUnlocksAnOwnedTradingDayAndListedSymbol() {
        assertEquals(Duration.ofSeconds(2), server.maxAge());
        assertSame(channels,server.channels());
        assertEquals(Mode.LIVE,server.rules().mode());
        var day = LocalDate.of(2026,12,28);
        var rules = new LiveTradingRules(db,Clock.fixed(Instant.parse("2026-12-27T23:30:00Z"),ZoneOffset.UTC));
        var key = new MarketKey("9100Z9", MarketKey.Venue.KRX,day);
        long user = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        var broker = new BrokerAccount(db.queryForObject("""
                INSERT INTO broker_accounts(user_id,broker,is_mock,account_ref)
                VALUES (?,'KIS',false,?) RETURNING id
                """,Long.class,user,UUID.randomUUID()));
        assertTrue(rules.locked(user,broker));
        db.update("INSERT INTO live_buy_limits VALUES (?,?,1000,3000,3,false)",user,day);
        db.update("INSERT INTO live_trading_permissions(user_id,account_id,trading_day) VALUES (?,?,?)",user,broker.id(),day);
        assertTrue(rules.locked(user,broker));
        db.update("UPDATE live_trading_permissions SET locked=false WHERE user_id=?",user);
        assertFalse(rules.locked(user,broker));
        assertTrue(rules.locked(user+1,broker));
        assertFalse(rules.limits(user,broker,key,2000).allowed());
        db.update("INSERT INTO live_symbol_limits VALUES (?,?,?,?,2)",user,broker.id(),day,key.symbol());
        assertFalse(rules.limits(user,broker,key,2000).allowed());
        db.update("INSERT INTO stocks(market,symbol,isin,name,stock_type) VALUES ('KOSPI',?,'KR0000000000','sample','COMMON')",key.symbol());
        assertEquals(new LiveOrderController.Limits(true,5,2),rules.limits(user,broker,key,2000));
        for (var type : java.util.List.of("ETF","OTHER","REIT","PREFERRED","COMMON")) {
            db.update("UPDATE stocks SET stock_type=? WHERE symbol=?",type,key.symbol());
            assertEquals(type.equals("COMMON") || type.equals("PREFERRED"),
                    rules.limits(user,broker,key,2000).allowed(),type);
        }
        var nxt = new MarketKey(key.symbol(), MarketKey.Venue.NXT, day);
        assertFalse(rules.limits(user, broker, nxt, 2000).allowed());
        db.update("UPDATE live_symbol_limits SET nxt_enabled=true WHERE user_id=?", user);
        assertEquals(new LiveOrderController.Limits(true,5,2), rules.limits(user, broker, nxt, 2000));
        assertFalse(rules.limits(user, broker, new MarketKey(key.symbol(), MarketKey.Venue.INTEGRATED, day), 2000).allowed());
        var second = new MarketKey("9200Y7", MarketKey.Venue.NXT, day);
        db.update("INSERT INTO stocks(market,symbol,isin,name,stock_type) VALUES ('KOSDAQ',?,'KR0000000001','second','COMMON')", second.symbol());
        db.update("INSERT INTO live_symbol_limits(user_id,account_id,trading_day,symbol,max_quantity,nxt_enabled) VALUES (?,?,?,?,?,true)",
                user, broker.id(), day, second.symbol(), 17);
        assertEquals(new LiveOrderController.Limits(true, 10, 17), rules.limits(user, broker, second, 7180));
        db.update("UPDATE live_symbol_limits SET max_quantity=41 WHERE user_id=? AND symbol=?", user, second.symbol());
        assertEquals(new LiveOrderController.Limits(true, 10, 41), rules.limits(user, broker, second, 7180));
        assertEquals(new LiveOrderController.Limits(true, 5, 2), rules.limits(user, broker, nxt, 2000));
        db.update("UPDATE live_symbol_limits SET nxt_enabled=false WHERE user_id=?", user);
        assertFalse(rules.limits(user, broker, nxt, 2000).allowed());
        assertTrue(rules.limits(user, broker, key, 2000).allowed());
        assertFalse(rules.limits(user,broker,new MarketKey(key.symbol(),key.venue(),day.plusDays(1)),0).allowed());
        db.update("UPDATE stocks SET is_active=false WHERE symbol=?",key.symbol());
        assertFalse(rules.limits(user,broker,key,2000).allowed());
        db.update("UPDATE stocks SET is_active=true WHERE symbol=?",key.symbol());
        db.update("UPDATE live_trading_permissions SET locked=true WHERE user_id=?",user);
        assertFalse(rules.limits(user,broker,key,2000).allowed());
        assertTrue(rules.locked(user,broker));
        assertTrue(kis.requests.isEmpty());
    }

    @Test void equityTicksChangeAtEachBoundary() {
        long[] prices = {1999,2000,4999,5000,19999,20000,49999,50000,199999,200000,499999,500000};
        long[] ticks = {1,5,5,10,10,50,50,100,100,500,500,1000};
        for (int i=0;i<prices.length;i++) assertEquals(ticks[i],LiveTradingRules.tick(prices[i]));
    }
}
