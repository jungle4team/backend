package com.stock.api.market.kiwoom;

import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import java.io.*;
import java.time.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.market.stream.MarketDataProvider.KST;

final class KiwoomStore {
    record Cursor(long session, long feed, long ack) {
        LocalDate day() { return KiwoomRow.instant(session).atZone(KST).toLocalDate(); }
    }
    record Commit(long ack, List<KiwoomRow> added, List<MinuteCandle> bars) {}
    static final class Gap extends RuntimeException {
        final long ack;
        Gap(long ack) { this.ack = ack; }
    }

    private final String collector;
    private final Venue venue;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    final KiwoomHistory history;

    KiwoomStore(String collector, JdbcTemplate db, TransactionTemplate tx, ObjectMapper json) {
        this(collector,db,tx,json,null);
    }

    KiwoomStore(String collector, JdbcTemplate db, TransactionTemplate tx, ObjectMapper json, java.nio.file.Path daily) {
        this(collector, db, tx, json, daily, Venue.KRX);
    }

    KiwoomStore(String collector, JdbcTemplate db, TransactionTemplate tx, ObjectMapper json,
                java.nio.file.Path daily, Venue venue) {
        this.venue = venue;
        history = new KiwoomHistory(db,collector,daily);
        this.collector = collector;
        this.db = db;
        this.tx = tx;
        this.json = json;
    }

    Cursor connect(long session) {
        return db.query("""
                INSERT INTO kiwoom_cursor AS c (collector,session_us,feed_id)
                VALUES (?,?,nextval('kiwoom_feed_ids'))
                ON CONFLICT(collector) DO UPDATE SET session_us=excluded.session_us, feed_id=excluded.feed_id,
                    ack=CASE WHEN c.session_us=excluded.session_us THEN c.ack ELSE 0 END
                WHERE c.session_us<=excluded.session_us
                RETURNING feed_id,ack
                """, (r,i) -> new Cursor(session,r.getLong(1),r.getLong(2)), collector,session)
                .stream().findFirst().orElseThrow(IllegalStateException::new);
    }

    void recordOpen(Cursor cursor, long seq, Instant at) {
        db.update("""
                INSERT INTO kiwoom_trading_days(collector,trading_day,observed_at,session_us,trade_seq)
                VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
                """,collector,cursor.day(),at.atOffset(ZoneOffset.UTC),cursor.session(),seq);
    }

    Instant observedOpen(LocalDate day) {
        return db.query("SELECT observed_at FROM kiwoom_trading_days WHERE collector=? AND trading_day=?",
                (r,i)->r.getObject(1,OffsetDateTime.class).toInstant(),collector,day)
                .stream().findFirst().orElse(null);
    }

    Commit append(Cursor cursor, List<List<String>> raw, List<KiwoomRow> rows,
                  java.util.function.Consumer<List<KiwoomRow>> observe) {
        return tx.execute(status -> {
            long ack = db.queryForObject("""
                    SELECT ack FROM kiwoom_cursor WHERE collector=? AND session_us=? AND feed_id=? FOR UPDATE
                    """, Long.class,collector,cursor.session(),cursor.feed());
            int start = 0;
            while (start < rows.size() && rows.get(start).seq() <= ack) start++;
            if (start == rows.size()) return new Commit(ack,List.of(),List.of());
            var added = rows.subList(start,rows.size());
            long previous = ack;
            for (var row : added) if (row.seq()!=++ack) throw new Gap(previous);
            db.update("""
                    INSERT INTO kiwoom_batches(collector,session_us,first_seq,last_seq,payload_gzip)
                    VALUES (?,?,?,?,?)
                    """,collector,cursor.session(),added.getFirst().seq(),ack,compress(raw.subList(start,raw.size())));
            var bars = merge(cursor,added);
            observe.accept(added);
            db.update("UPDATE kiwoom_cursor SET ack=? WHERE collector=? AND feed_id=?",ack,collector,cursor.feed());
            return new Commit(ack,added,bars);
        });
    }

    private byte[] compress(List<List<String>> rows) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new GZIPOutputStream(bytes)) {
            out.write(json.writeValueAsBytes(rows));
        } catch (IOException error) { throw new UncheckedIOException(error); }
        return bytes.toByteArray();
    }

    private static final String COLUMNS = "symbol,minute,open,high,low,close,volume";

    // Aggregate a bounded frame in one round trip. Exchange time orders prints, then session and sequence.
    private List<MinuteCandle> merge(Cursor cursor,List<KiwoomRow> added) {
        var trades = new ArrayList<Map<String,Object>>();
        for (var row : added) {
            var t = row.trade();
            if (t == null) continue;
            var order = t.time().toSecondOfDay() + "/" + cursor.session() + "/" + (1_000_000_000_000L+row.seq());
            trades.add(Map.of("symbol", t.symbol(), "minute", t.time().withSecond(0).toString(),
                    "k",order,"p",t.price(),"q",t.quantity()));
        }
        if (trades.isEmpty()) return List.of();
        return db.query("""
                INSERT INTO kiwoom_minutes AS m
                    (collector,trading_day,symbol,minute,first_key,last_key,open,high,low,close,volume,trades)
                SELECT ?,?,symbol,minute,min(k),max(k),(array_agg(p ORDER BY k))[1],max(p),min(p),
                       (array_agg(p ORDER BY k DESC))[1],sum(q),count(*)
                FROM jsonb_to_recordset(?::jsonb) AS t(symbol text, minute time, k text COLLATE "C", p bigint,q bigint)
                GROUP BY symbol,minute
                ON CONFLICT (collector,trading_day,symbol,minute) DO UPDATE SET
                  open=CASE WHEN excluded.first_key<m.first_key THEN excluded.open ELSE m.open END,
                  close=CASE WHEN excluded.last_key>m.last_key THEN excluded.close ELSE m.close END,
                  first_key=least(m.first_key,excluded.first_key),last_key=greatest(m.last_key,excluded.last_key),
                  high=greatest(m.high,excluded.high),low=least(m.low,excluded.low),
                  volume=m.volume+excluded.volume,trades=m.trades+excluded.trades
                RETURNING
                """ + COLUMNS, (r,i) -> bar(r,cursor.day()),collector,cursor.day(),json.writeValueAsString(trades));
    }

    private MinuteCandle bar(java.sql.ResultSet r, LocalDate day) throws java.sql.SQLException {
        return new MinuteCandle(new MarketKey(r.getString(1), venue, day),
                r.getObject(2,LocalTime.class),r.getLong(3),r.getLong(4),r.getLong(5),r.getLong(6),
                r.getLong(7),MinuteCandle.State.PROVISIONAL);
    }

    List<MinuteCandle> before(MarketKey key, Optional<LocalTime> before, int limit) {
        if (key.venue()!=venue || limit<1 || limit>1000) throw new IllegalArgumentException();
        var rows = db.query("SELECT " + COLUMNS + """
                 FROM kiwoom_minutes WHERE collector=? AND trading_day=? AND symbol=? AND minute<?
                 ORDER BY minute DESC LIMIT ?
                """, (r,i)->bar(r,key.tradingDay()),collector,key.tradingDay(),key.symbol(),
                before.orElse(LocalTime.of(23,59)),limit);
        return List.copyOf(rows.reversed());
    }
}
