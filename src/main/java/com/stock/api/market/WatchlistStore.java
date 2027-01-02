package com.stock.api.market;

import java.time.Instant;
import org.springframework.context.ApplicationEventPublisher;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Profile("!demo & (google | (local & !prod))")
public class WatchlistStore {
    record WatchlistItem(long stockId, String symbol, String name, String market, String stockType,
                         String currency, boolean active, Instant addedAt) {}

    private final JdbcTemplate db;

    public record MembershipChanged(long userId) {}
    private final ApplicationEventPublisher events;

    WatchlistStore(JdbcTemplate db, ApplicationEventPublisher events) {
        this.events = events;
        this.db = db;
    }

    List<WatchlistItem> list(long userId) {
        return list(userId, 0, Integer.MAX_VALUE);
    }

    List<WatchlistItem> list(long userId, int offset, int limit) {
        return db.query("""
                SELECT w.stock_id, s.symbol, s.name, s.market, s.stock_type, s.currency, s.is_active, w.added_at
                FROM watchlists w JOIN stocks s ON s.id = w.stock_id
                WHERE w.user_id = ?
                ORDER BY w.added_at DESC, w.stock_id DESC LIMIT ? OFFSET ?
                """, (rs, row) -> new WatchlistItem(rs.getLong("stock_id"), rs.getString("symbol"),
                rs.getString("name"), rs.getString("market"), rs.getString("stock_type"),
                rs.getString("currency"), rs.getBoolean("is_active"), rs.getTimestamp("added_at").toInstant()),
                userId, limit, offset);
    }

    /** 종목코드만 필요한 다른 모듈용. 상장폐지된 관심종목의 코드도 담는다. */
    public List<String> symbols(long userId) {
        return list(userId).stream().map(WatchlistItem::symbol).distinct().toList();
    }

    @Transactional
    public boolean add(long userId, long stockId) {
        // Hold the listing's active state through insertion while the master can refresh concurrently.
        if (db.queryForList("SELECT id FROM stocks WHERE id = ? AND is_active FOR SHARE",
                Long.class, stockId).isEmpty()) return false;
        int inserted = db.update("""
                INSERT INTO watchlists (user_id, stock_id) VALUES (?, ?)
                ON CONFLICT (user_id, stock_id) DO NOTHING
                """, userId, stockId);
        if (inserted > 0) events.publishEvent(new MembershipChanged(userId));
        return true;
    }

    @Transactional
    void remove(long userId, long stockId) {
        if (db.update("DELETE FROM watchlists WHERE user_id = ? AND stock_id = ?", userId, stockId)>0)
            events.publishEvent(new MembershipChanged(userId));
    }
}
