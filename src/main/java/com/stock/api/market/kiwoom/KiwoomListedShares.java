package com.stock.api.market.kiwoom;

import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.model.TradeTick;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/** Exact share counts, never the rounded thousands in a public master. One immutable file per session. */
final class KiwoomListedShares {
    private final Path directory;
    private LocalDate loaded;
    private Map<String, Long> shares = Map.of();

    KiwoomListedShares(Path directory) {
        this.directory = directory;
    }

    synchronized Long marketCap(TradeTick tick) {
        if (directory == null) return null;
        var day = tick.date();
        if (!day.equals(loaded)) {
            var path = directory.resolve("listed-shares").resolve(day + ".csv");
            if (!Files.isRegularFile(path)) return null;
            try {
                shares = read(path, day);
                loaded = day;
            } catch (IOException | NumberFormatException invalid) {
                return null;
            }
        }
        var count = shares.get(tick.symbol());
        if (count == null) return null;
        try {
            return Math.multiplyExact(count, tick.price());
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    private static Map<String, Long> read(Path path, LocalDate day) throws IOException {
        if (Files.size(path) > 1_000_000) throw new IOException("Share file too large");
        var result = new HashMap<String,Long>();
        try (var reader = Files.newBufferedReader(path)) {
            if (!"tradingDay,symbol,listedShares".equals(reader.readLine())) throw new IOException("Invalid header");
            for (String line; (line = reader.readLine()) != null;) {
                String[] row = line.split(",",-1);
                if (row.length != 3 || !day.toString().equals(row[0]) || !StockSymbol.valid(row[1])
                        || result.size() >= 10_000) throw new IOException("Invalid listing");
                long count = Long.parseLong(row[2]);
                if (count <= 0 || result.putIfAbsent(row[1],count) != null) throw new IOException("Invalid shares");
            }
        }
        return Map.copyOf(result);
    }
}
