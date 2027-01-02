package com.stock.api.market;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import static com.stock.api.market.KisStockMaster.*;

/** Optional reference data only. Never opens a quote socket or uses account credentials. */
public final class KiwoomReference {
    public record Entry(String isin, String type, LocalDate asOf) {}
    private record Item(Market market, Listing listing, LocalDate date) {}
    private final Map<String,Item> listings = new HashMap<>();

    public static KiwoomReference load(String source) throws IOException {
        if (source.isBlank()) return new KiwoomReference();
        var snapshots = new ArrayList<Snapshot>();
        for (var market : Market.values()) {
            Snapshot snapshot;
            if ("public".equals(source)) {
                snapshot = new KisStockMaster().download(market);
            } else {
                try (var input = Files.newInputStream(Path.of(source).resolve(market.file()+".zip"))) {
                    snapshot = parse(market,input);
                    validateSize(snapshot);
                }
            }
            snapshots.add(snapshot);
        }
        return new KiwoomReference(snapshots.toArray(Snapshot[]::new));
    }

    KiwoomReference(Snapshot... snapshots) throws IOException {
        var today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        var ids = new HashSet<String>();
        for (var snapshot : snapshots) {
            if (snapshot.sourceDate().isAfter(today)) throw new IOException("Future stock master");
            for (var listing : snapshot.listings()) {
                var item = new Item(snapshot.market(),listing,snapshot.sourceDate());
                if (!ids.add(listing.isin()) || listings.putIfAbsent(listing.symbol(),item)!=null)
                    throw new IOException("Ambiguous reference listing");
            }
        }
    }

    public Optional<Entry> match(String symbol, String group, String name) {
        var item = listings.get(symbol);
        if (item == null || group.equals("ETN")) return Optional.empty();
        var listing = item.listing();
        var expected = listing.type() == StockType.ETF ? "ETF" : item.market().name();
        if (!expected.equals(group) || (group.equals("ETF") && item.market()!=Market.KOSPI)
                || !listing.name().replace(" ","").equals(name.replace(" ",""))) return Optional.empty();
        return Optional.of(new Entry(listing.isin(),listing.type().name(),item.date()));
    }
}
