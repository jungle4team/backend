package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcCandleStore implements CandleStore {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public JdbcCandleStore(DataSource source) {
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @Override public Source source() { return Source.LIVE; }

    @Override public void save(MinuteCandle row) { write(row, false); }

    private void write(MinuteCandle row, boolean history) {
        var m = row.market();
        db.update("""
                INSERT INTO minute_candles (symbol,venue,trading_day,minute_start,open_price,high_price,
                    low_price,close_price,volume,state) VALUES (?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT (symbol,venue,trading_day,minute_start) DO UPDATE SET
                    open_price=excluded.open_price, high_price=excluded.high_price,
                    low_price=excluded.low_price, close_price=excluded.close_price,
                    volume=excluded.volume, state=excluded.state
                WHERE minute_candles.state = 'PROVISIONAL'
                  AND (NOT ? OR excluded.volume >= minute_candles.volume)
                """, m.symbol(), m.venue().name(), m.tradingDay(), row.start(), row.open(), row.high(), row.low(),
                row.close(), row.volume(), row.state().name(), history);
    }

    @Override public void backfill(List<MinuteCandle> rows, BooleanSupplier allowed) {
        tx.executeWithoutResult(status -> {
            for (var row : rows) {
                if (!allowed.getAsBoolean()) throw new CancellationException();
                if (row.state() != MinuteCandle.State.CONFIRMED) throw new IllegalArgumentException("Unconfirmed history");
                write(row, true);
            }
            if (!allowed.getAsBoolean()) throw new CancellationException();
        });
    }

    @Override public void replace(MarketKey market, LocalTime from, LocalTime through, List<MinuteCandle> rows) {
        if (from.isAfter(through)) throw new IllegalArgumentException("Invalid candle range");
        var copy = List.copyOf(rows);
        var seen = new HashSet<LocalTime>();
        for (var row : copy) {
            if (!market.equals(row.market()) || row.state() != MinuteCandle.State.CONFIRMED
                    || row.start().isBefore(from) || row.start().isAfter(through) || !seen.add(row.start()))
                throw new IllegalArgumentException("Invalid replacement row");
        }
        tx.executeWithoutResult(status -> {
            db.update("""
                    DELETE FROM minute_candles WHERE symbol=? AND venue=? AND trading_day=?
                        AND minute_start BETWEEN ? AND ?
                    """, market.symbol(), market.venue().name(), market.tradingDay(), from, through);
            copy.forEach(this::save);
        });
    }

    @Override public List<MinuteCandle> before(MarketKey m, Optional<LocalTime> exclusive, int limit) {
        if (limit < 1) throw new IllegalArgumentException("Invalid limit");
        var rows = db.query("""
                SELECT minute_start,open_price,high_price,low_price,close_price,volume,state
                FROM minute_candles WHERE symbol=? AND venue=? AND trading_day=?
                  AND minute_start < COALESCE(CAST(? AS time), TIME '24:00')
                ORDER BY minute_start DESC LIMIT ?
                """, (rs, i) -> new MinuteCandle(m, rs.getObject(1, LocalTime.class),
                        rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                        rs.getLong(6), MinuteCandle.State.valueOf(rs.getString(7))),
                m.symbol(), m.venue().name(), m.tradingDay(), exclusive.orElse(null), limit);
        return List.copyOf(rows.reversed());
    }
}
