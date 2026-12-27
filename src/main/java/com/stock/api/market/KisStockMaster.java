package com.stock.api.market;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.zip.ZipInputStream;
import org.springframework.stereotype.Component;

/** 공개 마스터 전용. 계좌 키와 토큰을 사용하지 않는다. */
@Component
class KisStockMaster {
    enum Market {
        KOSPI(227, 158), KOSDAQ(221, 153);

        final int tailSize;
        final int preferredOffset;

        Market(int tailSize, int preferredOffset) {
            this.tailSize = tailSize;
            this.preferredOffset = preferredOffset;
        }

        String file() {
            return name().toLowerCase(Locale.ROOT) + "_code.mst";
        }
    }

    enum StockType { COMMON, PREFERRED, ETF, REIT, OTHER }
    record Listing(String symbol, String isin, String name, StockType type) {}
    record Snapshot(Market market, LocalDate sourceDate, List<Listing> listings) {}

    private static final Charset CP949 = Charset.forName("MS949");
    private static final int MAX_ZIP = 4 * 1024 * 1024;
    private static final String BASE_URL = "https://new.real.download.dws.co.kr/common/master/";

    Snapshot download(Market market) throws IOException {
        var uri = URI.create(BASE_URL + market.file() + ".zip");
        var connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        try {
            if (connection.getResponseCode() != 200) throw new IOException("마스터 다운로드 실패");
            try (var input = connection.getInputStream()) {
                var snapshot = parse(market, input);
                validateSize(snapshot);
                return snapshot;
            }
        } finally {
            connection.disconnect();
        }
    }

    // 빈 파일, 일부만 생성된 파일, 필드 위치 변경을 최초 적재 때도 걸러낸다.
    static void validateSize(Snapshot snapshot) throws IOException {
        var counts = new EnumMap<StockType, Integer>(StockType.class);
        for (var row : snapshot.listings()) counts.merge(row.type(), 1, Integer::sum);
        int common = counts.getOrDefault(StockType.COMMON, 0);
        if (snapshot.market() == Market.KOSDAQ ? common < 1000
                : common < 500 || counts.getOrDefault(StockType.ETF, 0) < 500
                || counts.getOrDefault(StockType.PREFERRED, 0) < 50) {
            throw new IOException("마스터 종목 수 부족");
        }
    }

    static Snapshot parse(Market market, InputStream input) throws IOException {
        byte[] packed = input.readNBytes(MAX_ZIP + 1);
        if (packed.length > MAX_ZIP) throw new IOException("마스터 압축 파일 크기 초과");
        try (var zip = new ZipInputStream(new ByteArrayInputStream(packed))) {
            var entry = zip.getNextEntry();
            if (entry == null || !market.file().equals(entry.getName()) || entry.getTimeLocal() == null) {
                throw new IOException("마스터 ZIP 항목 오류");
            }
            byte[] bytes = zip.readNBytes(2 * MAX_ZIP + 1);
            if (bytes.length > 2 * MAX_ZIP || zip.getNextEntry() != null) throw new IOException("마스터 ZIP 구조 오류");
            List<Listing> listings = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            int start = 0;
            for (int i = 0; i <= bytes.length; i++) {
                if (i != bytes.length && bytes[i] != '\n') continue;
                if (i == bytes.length && start == i) break;
                int end = i > start && bytes[i - 1] == '\r' ? i - 1 : i;
                if (end - start != 61 + market.tailSize) throw new IOException("마스터 레코드 길이 오류");
                var row = listing(market, bytes, start);
                if (row != null) {
                    if (!seen.add(row.symbol())) throw new IOException("마스터 종목 코드 중복");
                    listings.add(row);
                }
                start = i + 1;
            }
            if (listings.isEmpty()) throw new IOException("빈 종목 마스터");
            return new Snapshot(market, entry.getTimeLocal().toLocalDate(), List.copyOf(listings));
        }
    }

    private static Listing listing(Market market, byte[] row, int start) throws IOException {
        // 한투 고정 폭은 문자 수가 아닌 바이트 수다. 앞 9 + 12 + 40바이트 뒤에 시장별 필드가 온다.
        int tail = start + 61;
        String group = new String(row, tail, 2, StandardCharsets.US_ASCII);
        StockType type = switch (group) {
            case "ST" -> switch (row[tail + market.preferredOffset]) {
                case '0' -> StockType.COMMON;
                case '1', '2', '9' -> StockType.PREFERRED;
                default -> throw new IOException("알 수 없는 우선주 구분");
            };
            case "EF" -> StockType.ETF;
            case "RT" -> StockType.REIT;
            case "IF", "DR", "FS" -> StockType.OTHER;
            default -> null; // ETN, 신주인수권 등은 검색 대상에서 제외한다.
        };
        if (type == null) return null;
        String symbol = new String(row, start, 9, StandardCharsets.US_ASCII).strip();
        String isin = new String(row, start + 9, 12, StandardCharsets.US_ASCII);
        String name = CP949.newDecoder().decode(ByteBuffer.wrap(row, start + 21, 40)).toString().strip();
        if (!symbol.matches("[0-9A-Z]{6}") || !isin.matches("[A-Z0-9]{12}") || name.isEmpty()
                || name.chars().anyMatch(Character::isISOControl)) throw new IOException("마스터 종목 정보 오류");
        return new Listing(symbol, isin, name, type);
    }
}
