package com.stock.api.alert;

import com.stock.api.kis.KisProfiles;
import com.stock.api.market.WatchlistStore;
import org.springframework.transaction.event.TransactionalEventListener;
import com.stock.api.market.model.MarketKey.Venue;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static com.stock.api.alert.MarketWatch.*;
import static org.springframework.http.HttpStatus.*;

@Component
@Profile(KisProfiles.PRODUCTION)
public class MarketWatchStore {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AtomicLong revision = new AtomicLong();

    MarketWatchStore(JdbcTemplate db, TransactionTemplate tx) {
        this.db = db;
        this.tx = tx;
    }
    record Armed(long owner, MarketWatch watch, String symbol, Instant since) {}
    long revision() { return revision.get(); }

    @TransactionalEventListener
    public void membershipChanged(WatchlistStore.MembershipChanged change) {
        revision.incrementAndGet();
    }

    private MarketWatch watch(ResultSet r, int i) throws SQLException {
        return new MarketWatch(r.getObject("id",UUID.class),Scope.valueOf(r.getString("scope")),r.getString("symbol"),Venue.KRX,
                Condition.valueOf(r.getString("condition_name")),r.getObject("target_price",Long.class),
                r.getObject("reference_price",Long.class),r.getBigDecimal("drop_percent"),
                r.getBigDecimal("volume_multiple"),r.getObject("min_amount",Long.class),
                r.getInt("cooldown_seconds"),r.getBoolean("active") ? State.ACTIVE : State.PAUSED);
    }
    public MarketWatch create(long owner, Request request) {
        var w = request.validate();
        var result = db.query("""
                INSERT INTO member_market_watches(id,user_id,scope,symbol,condition_name,target_price,reference_price,
                  drop_percent,volume_multiple,min_amount,cooldown_seconds)
                SELECT ?,?,?,?,?,?,?,?,?,?,? WHERE ? OR EXISTS(SELECT 1 FROM stocks WHERE symbol=? AND is_active)
                RETURNING *
                """,this::watch,w.id(),owner,w.scope().name(),w.symbol(),w.condition().name(),w.targetPrice(),w.referencePrice(),
                w.dropPercent(),w.volumeMultiple(),w.minTradeAmountKrw(),w.cooldownSeconds(),w.scope()==Scope.WATCHLIST,w.symbol())
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(BAD_REQUEST));
        revision.incrementAndGet();
        return result;
    }

    public List<MarketWatch> list(long owner) {
        return db.query("SELECT * FROM member_market_watches WHERE user_id=? ORDER BY symbol,id",this::watch,owner);
    }
    public MarketWatch change(long owner,UUID id,boolean active) {
        var result = db.query("""
                UPDATE member_market_watches SET active=?,
                  armed_at=CASE WHEN active<>? THEN clock_timestamp() ELSE armed_at END
                WHERE user_id=? AND id=? RETURNING *
                """,this::watch,active,active,owner,id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
        revision.incrementAndGet();
        return result;
    }
    public void delete(long owner,UUID id) {
        if (db.update("DELETE FROM member_market_watches WHERE user_id=? AND id=?",owner,id)!=1)
            throw new ResponseStatusException(NOT_FOUND);
        revision.incrementAndGet();
    }

    List<Armed> active() {
        return db.query("""
                SELECT a.*,a.symbol AS target,a.armed_at AS effective FROM member_market_watches a
                WHERE a.active AND a.scope='SYMBOL'
                UNION ALL
                SELECT a.*,s.symbol,greatest(a.armed_at,w.added_at) FROM member_market_watches a
                JOIN watchlists w ON a.user_id=w.user_id JOIN stocks s ON s.id=w.stock_id
                WHERE a.active AND a.scope='WATCHLIST' AND s.is_active ORDER BY id
                """, (r,i) -> new Armed(r.getLong("user_id"),watch(r,i),
                        r.getString("target"),r.getTimestamp("effective").toInstant()));
    }

    // Serialize only competing notifications for the same member, never take an order lock.
    boolean record(long owner, List<Armed> matches, long price, Instant minute, VolumeWindow.Bar bar,
                   Clock clock, BooleanSupplier fresh) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            String symbol = matches.getFirst().symbol();
            if (db.query("SELECT id FROM users WHERE id=? AND status='ACTIVE' FOR SHARE",
                    (r,i)->r.getLong(1),owner).isEmpty()) return false;
            db.queryForObject("SELECT pg_advisory_xact_lock(?)",Object.class,owner ^ 0x4d57415400000000L);
            // Lock membership until commit. Removal or re-add after evaluation invalidates the match.
            var membership = db.query("""
                    SELECT w.added_at FROM watchlists w JOIN stocks s ON s.id=w.stock_id
                    WHERE w.user_id=? AND s.symbol=? AND s.is_active FOR SHARE OF w,s
                    """,(r,i)->r.getTimestamp(1).toInstant(),owner,symbol);
            var current = db.query("""
                    SELECT id,armed_at,scope FROM member_market_watches
                    WHERE user_id=? AND (symbol=? OR scope='WATCHLIST') AND active ORDER BY id FOR UPDATE
                    """,(r,i)-> {
                        Instant armed = r.getTimestamp(2).toInstant();
                        if ("WATCHLIST".equals(r.getString(3))) {
                            if (membership.isEmpty()) return null;
                            if (membership.getFirst().isAfter(armed)) armed=membership.getFirst();
                        }
                        return Map.entry(r.getObject(1,UUID.class),armed);
                    },owner,symbol);
            var valid = matches.stream().filter(a->current.contains(Map.entry(a.watch.id(),a.since))).toList();
            if (valid.isEmpty()) return false;
            var now = clock.instant();
            // Price-only and volume notices cool down separately, so a spike cannot hide a target price.
            var last = db.query("""
                    SELECT next_allowed_at FROM member_market_notices
                    WHERE user_id=? AND symbol=? AND (volume IS NULL)=? ORDER BY id DESC LIMIT 1
                    """,(r,i)->r.getTimestamp(1).toInstant(),owner,symbol,bar==null);
            if (!last.isEmpty() && now.isBefore(last.getFirst()) || !fresh.getAsBoolean()) return false;
            int seconds = valid.stream().mapToInt(a->a.watch.cooldownSeconds()).max().orElseThrow();
            UUID[] ids = valid.stream().map(a->a.watch.id()).toArray(UUID[]::new);
            db.update("""
                    INSERT INTO member_market_notices(user_id,alert_ids,symbol,price,minute_at,volume,volume_ratio,
                      amount,created_at,next_allowed_at) VALUES (?,?,?,?,?,?,?,?,?,?)
                    """, owner,ids,symbol,price,Timestamp.from(minute),bar==null?null:bar.volume(),
                    bar==null?null:bar.ratio(),bar==null?null:bar.amount(),Timestamp.from(now),
                    Timestamp.from(now.plusSeconds(seconds)));
            if (!fresh.getAsBoolean()) { status.setRollbackOnly(); return false; }
            return true;
        }));
    }

    private Notice notice(ResultSet r,int i) throws SQLException {
        var read = r.getTimestamp("read_at");
        return new Notice(r.getLong("id"),Arrays.asList((UUID[])r.getArray("alert_ids").getArray()),
                r.getString("symbol"),Venue.KRX,r.getLong("price"),r.getTimestamp("minute_at").toInstant(),
                r.getObject("volume",Long.class),r.getBigDecimal("volume_ratio"),r.getObject("amount",Long.class),
                r.getTimestamp("created_at").toInstant(),read==null?null:read.toInstant());
    }
    public List<Notice> inbox(long owner,Long before) {
        return db.query("SELECT * FROM member_market_notices WHERE user_id=? AND id<? ORDER BY id DESC LIMIT 100",
                this::notice,owner,before==null?Long.MAX_VALUE:before);
    }
    public List<Notice> after(long owner,long cursor) {
        return db.query("SELECT * FROM member_market_notices WHERE user_id=? AND id>? ORDER BY id LIMIT 100",
                this::notice,owner,cursor);
    }
    public Notice read(long owner,long id) {
        return db.query("""
                UPDATE member_market_notices SET read_at=coalesce(read_at,clock_timestamp())
                WHERE user_id=? AND id=? RETURNING *
                """,this::notice,owner,id).stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND));
    }
}
