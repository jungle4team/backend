package com.stock.api.auth;

import com.stock.api.market.model.MarketKey;
import com.stock.api.order.guard.LiveOrderGuard.Mode;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.jdbc.core.JdbcTemplate;

/** No cached permissions. Both the draft check and the final dispatch read current server policy. */
record LiveTradingRules(JdbcTemplate db, Clock clock, boolean krxOnly) implements LiveOrderController.Rules {
    LiveTradingRules(JdbcTemplate db, Clock clock) { this(db,clock,false); }
    private static final LiveOrderController.Limits DENIED = new LiveOrderController.Limits(false, 0, 0);
    private static final String ACCESS = """
            FROM live_trading_permissions p
            JOIN broker_accounts b ON b.id=p.account_id AND b.user_id=p.user_id
            WHERE p.user_id=? AND p.account_id=? AND p.trading_day=? AND NOT p.locked
              AND b.broker='KIS' AND NOT b.is_mock AND b.disconnected_at IS NULL
            """;

    private LocalDate today() { return LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul"))); }
    @Override public boolean manualLimits() { return true; }
    public Mode mode() { return Mode.LIVE; }

    public boolean locked(long user, BrokerAccount account) {
        return !Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 " + ACCESS + ")",
                Boolean.class, user, account.id(), today()));
    }

    public LiveOrderController.Limits limits(long user, BrokerAccount account, MarketKey key, long price) {
        if (key.venue() == MarketKey.Venue.INTEGRATED || (krxOnly && key.venue()!=MarketKey.Venue.KRX) || !today().equals(key.tradingDay()) || price < 0) return DENIED;
        var matches = db.queryForList("""
                SELECT l.max_quantity
                FROM live_symbol_limits l
                JOIN stocks s ON s.symbol=l.symbol AND s.is_active AND s.currency='KRW'
                WHERE l.symbol=? AND l.user_id=? AND l.account_id=? AND l.trading_day=?
                  AND (? OR l.nxt_enabled)
                  AND s.stock_type IN ('COMMON','PREFERRED')
                  AND EXISTS (SELECT 1
                """ + ACCESS + ")", Long.class, key.symbol(), user, account.id(), key.tradingDay(), key.venue() == MarketKey.Venue.KRX,
                user, account.id(), key.tradingDay());
        if (matches.size() != 1) return DENIED;
        return new LiveOrderController.Limits(true, tick(price), matches.getFirst());
    }

    // KOSPI/KOSDAQ equities only. Use the requested price, not the most recent trade.
    static long tick(long price) {
        if (price < 2_000) return 1;
        if (price < 5_000) return 5;
        if (price < 20_000) return 10;
        if (price < 50_000) return 50;
        if (price < 200_000) return 100;
        return price < 500_000 ? 500 : 1_000;
    }
}
