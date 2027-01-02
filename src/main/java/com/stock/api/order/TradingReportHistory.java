package com.stock.api.order;

import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.kis.KisProfiles;
import com.stock.api.order.TradingHistoryStore.ReportDay;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** The last recorded buy policy is user-wide. Its daily amount is not a loss threshold. */
@Service
@Profile(KisProfiles.ACCOUNT)
public class TradingReportHistory {
    public record UserBuyLimit(long perOrderKrw, long dailyAmountKrw, long dailyOrders, boolean lossLimitReached) {}
    public record Period(Map<LocalDate, ReportDay> days, Map<LocalDate, UserBuyLimit> limits) {}

    private final JdbcTemplate db;
    private final TradingHistoryStore history;

    TradingReportHistory(JdbcTemplate db, TradingHistoryStore history) {
        this.db = db;
        this.history = history;
    }

    public Period read(Binding owner, LocalDate from, LocalDate to) {
        var limits = new HashMap<LocalDate, UserBuyLimit>();
        db.query("""
                SELECT trading_day, per_order, daily_amount, daily_orders, loss_limit_reached
                FROM live_buy_limits WHERE user_id = ? AND trading_day BETWEEN ? AND ?
                """, rs -> {
            limits.put(rs.getObject(1, LocalDate.class),
                    new UserBuyLimit(rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getBoolean(5)));
        }, owner.userId(), from, to);
        return new Period(history.reportDays(owner.accountId(), from, to), limits);
    }
}
