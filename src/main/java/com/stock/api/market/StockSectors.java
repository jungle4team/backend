package com.stock.api.market;

import com.stock.api.market.KisStockMaster.Listing;
import com.stock.api.market.KisStockMaster.StockType;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
class StockSectors {
    record Mapping(String sourceSymbol, String code, String basis, boolean needsReview, LocalDate asOf) {}
    private final Map<String, String> names = new TreeMap<>();
    private final Map<String, Mapping> bySymbol = new HashMap<>();

    StockSectors() throws IOException {
        var file = new ClassPathResource("stock-sectors.tsv");
        try (var reader = new BufferedReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
            if (!"stock_code\tsector_code\tsector_name\tbasis\tneeds_review\tas_of".equals(reader.readLine())) {
                throw new IOException("섹터 파일 헤더 오류");
            }
            for (String line; (line = reader.readLine()) != null; ) {
                String[] fields = line.split("\t", -1);
                if (fields.length != 6 || !fields[0].matches("[0-9A-Z]{6}") || !fields[1].matches("[A-Z_]+")
                        || fields[2].isBlank() || fields[3].isBlank() || !fields[4].matches("Y?")) {
                    throw new IOException("섹터 매핑 형식 오류");
                }
                String old = names.putIfAbsent(fields[1], fields[2]);
                var mapping = new Mapping(fields[0], fields[1], fields[3], fields[4].equals("Y"), LocalDate.parse(fields[5]));
                if ((old != null && !old.equals(fields[2])) || bySymbol.putIfAbsent(fields[0], mapping) != null) {
                    throw new IOException("섹터명 불일치 또는 종목 중복");
                }
            }
            if (names.isEmpty()) throw new IOException("섹터 매핑 없음");
        }
    }

    Map<String, String> names() {
        return Collections.unmodifiableMap(names);
    }

    Mapping lookup(Listing stock, Map<String, Listing> sameMarket) {
        if (stock.type() == StockType.ETF) return null;
        Mapping direct = bySymbol.get(stock.symbol());
        if (direct != null || stock.type() != StockType.PREFERRED) return direct;
        // 우선주는 같은 시장에 보통주가 있고 두 표준코드의 국내 발행사 부분이 일치할 때만 연결한다.
        String prefix = stock.symbol().substring(0, 5);
        Listing common = sameMarket.get(prefix + "0");
        if (common == null || common.type() != StockType.COMMON
                || !common.isin().startsWith("KR7" + prefix) || !stock.isin().startsWith("KR7" + prefix)) return null;
        return bySymbol.get(common.symbol());
    }
}
