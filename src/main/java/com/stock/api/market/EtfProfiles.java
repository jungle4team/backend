package com.stock.api.market;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** 배포된 분류표만 사용한다. 새 상품이나 변경된 상품에는 기존 분류를 적용하지 않는다. */
@Component
final class EtfProfiles {
    private static final String HEADER = "stock_code\tisin\tlisting_name\tindex_name\tmultiplier\tasset_type"
            + "\tregion\tstrategy\tsector_code\tbasis\tneeds_review\tas_of";
    private static final Set<String> ASSETS = Set.of("EQUITY", "BOND", "COMMODITY", "CURRENCY", "MIXED",
            "CASH", "REIT", "UNKNOWN");
    private static final Set<String> STRATEGIES = Set.of("STANDARD", "LEVERAGED", "INVERSE",
            "INVERSE_LEVERAGED", "COVERED_CALL", "ACTIVE", "UNKNOWN");
    private static final Set<String> REGIONS = Set.of("KR", "US", "JP", "CN", "IN", "TW", "VN", "ID", "RU",
            "MX", "SG", "DE", "EU", "ASIA", "LATAM", "EMERGING", "DEVELOPED", "GLOBAL", "MULTI", "UNKNOWN");

    record Entry(String symbol, String isin, String name, String index, BigDecimal multiplier, String asset,
                 String region, String strategy, String sector, String basis, boolean review, LocalDate asOf) {}

    private final List<Entry> entries;

    EtfProfiles(StockSectors sectors) throws IOException {
        try (var input = new ClassPathResource("etf-sectors.tsv").getInputStream()) {
            entries = read(new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)),
                    sectors.names().keySet());
        }
    }

    List<Entry> entries() { return entries; }

    static List<Entry> read(BufferedReader reader, Set<String> sectors) throws IOException {
        if (!HEADER.equals(reader.readLine())) throw new IOException("ETF 분류 헤더 오류");
        var result = new ArrayList<Entry>();
        var symbols = new HashSet<String>();
        var isins = new HashSet<String>();
        for (String line; (line = reader.readLine()) != null; ) {
            String[] f = line.split("\t", -1);
            if (f.length != 12 || !f[0].matches("[0-9A-Z]{6}") || !f[1].matches("[A-Z0-9]{12}")
                    || f[2].isBlank() || f[2].length() > 160 || f[3].isBlank() || f[3].length() > 200
                    || !f[4].matches("-?[0-9]{1,6}(\\.[0-9]{1,10})?")
                    || !ASSETS.contains(f[5]) || !REGIONS.contains(f[6]) || !STRATEGIES.contains(f[7])
                    || !f[9].matches("[A-Z_]{1,32}") || f[9].equals("UNMAPPED") || !f[10].matches("[YN]")
                    || !symbols.add(f[0]) || !isins.add(f[1])) {
                throw new IOException("ETF 분류 형식 오류 또는 중복, 행 " + (result.size() + 2));
            }
            String sector = f[8].isEmpty() ? null : f[8];
            boolean review = f[10].equals("Y");
            if (sector != null && (!sectors.contains(sector) || !f[5].equals("EQUITY") || review)
                    || !review && List.of(f[5], f[6], f[7]).contains("UNKNOWN")) {
                throw new IOException("ETF 섹터 또는 검토 표시 오류 " + f[0]);
            }
            result.add(new Entry(f[0], f[1], f[2], f[3], new BigDecimal(f[4]), f[5], f[6], f[7],
                    sector, f[9], review, LocalDate.parse(f[11])));
        }
        if (result.isEmpty()) throw new IOException("ETF 분류 자료 없음");
        return List.copyOf(result);
    }
}
