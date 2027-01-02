package com.stock.api.market.kiwoom;

import com.stock.api.market.KiwoomReference;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Only upgrade unclassified seed rows with a matching reference. Preserve verified and inactive listings. */
final class KiwoomMaster {
    private static final Pattern LINE = Pattern.compile("([A-Z0-9]{6})\\s*#\\s*(KOSPI|KOSDAQ|ETF|ETN)\\s+(.{1,160})");

    static void seed(Path file, JdbcTemplate db, TransactionTemplate tx) throws IOException {
        seed(file,KiwoomReference.load(""),db,tx);
    }

    static void seed(Path file, KiwoomReference reference, JdbcTemplate db, TransactionTemplate tx) throws IOException {
        if (Files.size(file) > 4_000_000) throw new IllegalArgumentException("Master too large");
        var seen = new HashSet<String>();
        var rows = new ArrayList<Object[]>();
        var upgrades = new ArrayList<Object[]>();
        for (var raw : Files.readAllLines(file)) {
            var line = raw.replace("\uFEFF", "").strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            var match = LINE.matcher(line);
            if (!match.matches() || !seen.add(match.group(1)) || seen.size() > 10_000)
                throw new IllegalArgumentException("Invalid labelled Kiwoom master");
            var group = match.group(2);
            var market = "KOSDAQ".equals(group) ? "KOSDAQ" : "KOSPI";
            var symbol = match.group(1);
            var name = match.group(3).strip();
            rows.add(new Object[]{market,symbol,name,group,symbol});
            reference.match(symbol,group,name).ifPresent(entry ->
                    upgrades.add(new Object[]{entry.isin(),entry.type(),market,symbol,name,group,entry.asOf()}));
        }
        if (rows.isEmpty()) throw new IllegalArgumentException("Empty Kiwoom master");
        tx.executeWithoutResult(status -> {
            db.execute("LOCK TABLE stock_master_syncs IN EXCLUSIVE MODE");
            db.batchUpdate("""
                    INSERT INTO stocks(market,symbol,name,kiwoom_group,stock_type)
                    SELECT ?,?,?,?,'OTHER' WHERE NOT EXISTS (SELECT 1 FROM stocks WHERE symbol=?)
                    ON CONFLICT DO NOTHING
                    """, rows);
            if (!upgrades.isEmpty()) db.batchUpdate("""
                    UPDATE stocks s SET isin=?,stock_type=?,updated_at=now()
                    WHERE s.market=? AND s.symbol=? AND s.name=? AND s.kiwoom_group=?
                      AND s.is_active AND s.isin IS NULL AND s.stock_type='OTHER'
                      AND NOT EXISTS (SELECT 1 FROM stock_master_syncs WHERE market=s.market AND source_date>?)
                      AND NOT EXISTS (SELECT 1 FROM stocks other WHERE other.symbol=s.symbol AND other.id<>s.id)
                    """, upgrades);
        });
    }
}
