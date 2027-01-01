package com.stock.api.briefing;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.stock.api.market.StockCatalog;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("!demo & (google | (local & !prod))")
class BriefingNewsService {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter HOUR_MINUTE = DateTimeFormatter.ofPattern("HH:mm");
    // 화면의 /\s+/처럼 전각 빈칸에서도 나눈다.
    private static final Pattern SPACES = Pattern.compile("(?U)\\s+");

    enum Access { FULL, EXCERPT, LINK_ONLY }

    record BriefingNews(
            @Schema(description = "출처 코드와 원문 ID", example = "PUBLISHER:102") String id,
            int version,
            @Schema(allowableValues = {"기사", "공시"}) String kind,
            LocalDate date,
            @Schema(description = "한국 시간 HH:mm. 발표 시각을 모르면 null", example = "14:20") String time,
            @Schema(description = "매체명") String source,
            String title,
            List<String> symbols,
            @Schema(description = "http·https 원문 주소. 없으면 null") String url,
            @Schema(description = "지금은 항상 null") OffsetDateTime updatedAt,
            @Schema(description = "정정 대상 공시의 id. 없으면 null", example = "DART:20261228000001") String originalId) {}

    record BriefingNewsDetail(
            @JsonUnwrapped BriefingNews news,
            @Schema(description = "access가 LINK_ONLY이면 null") String text,
            Access access) {}

    record BriefingStock(String symbol, String name,
            @Schema(description = "업종이 없으면 null") String sector,
            @Schema(description = "시세를 아직 연결하지 않아 null") BigDecimal changePct,
            @Schema(description = "시세를 아직 연결하지 않아 null") OffsetDateTime quoteAt) {}

    record BriefingFeed(OffsetDateTime asOf, List<String> warnings, List<BriefingNews> items,
            @Schema(description = "items의 종목 중 종목 목록에 있는 것") List<BriefingStock> stocks,
            @Schema(description = "backend#61 전까지 빈 배열") List<String> sectors,
            @Schema(description = "조건에 맞는 현재 전체 건수") long total,
            String nextCursor) {}

    record BriefingDocument(OffsetDateTime asOf, List<String> warnings, BriefingNewsDetail item) {}

    private final BriefingDocuments documents;
    private final StockCatalog catalog;

    BriefingNewsService(BriefingDocuments documents, StockCatalog catalog) {
        this.documents = documents;
        this.catalog = catalog;
    }

    BriefingFeed feed(String q, String kind, LocalDate from, LocalDate to, String sort, int limit, String cursor) {
        if (limit < 1 || limit > 50 || from != null && to != null && from.isAfter(to)) throw badRequest();
        checkYear(from);
        checkYear(to);
        String documentType = switch (kind) {
            case "전체" -> null;
            case "기사" -> "NEWS";
            case "공시" -> "DISCLOSURE";
            default -> throw badRequest();
        };
        boolean ascending = switch (sort) {
            case "asc" -> true;
            case "desc" -> false;
            default -> throw badRequest();
        };
        var search = new BriefingDocuments.Search(words(q), documentType, from, to);
        // 커서는 만든 조건에서만 쓴다. 조건이 바뀌면 건너뛰는 문서가 생긴다.
        String filter = String.join("\n", kind, sort, Objects.toString(from, ""), Objects.toString(to, ""),
                String.join(" ", search.words()));
        var after = cursor == null ? null : position(cursor, filter);

        // 한 건을 더 읽어 다음 페이지가 있는지 확인한다.
        var rows = documents.page(search, ascending, after, limit + 1);
        boolean more = rows.size() > limit;
        if (more) rows = rows.subList(0, limit);
        var items = rows.stream().map(BriefingNewsService::news).toList();
        String nextCursor = more ? cursor(filter, rows.getLast()) : null;
        return new BriefingFeed(now(), List.of(), items, stocks(items), List.of(), documents.count(search), nextCursor);
    }

    BriefingDocument document(String id, int version) {
        if (version < 1) throw badRequest();
        int colon = id.indexOf(':');
        if (colon < 0 || id.indexOf(0) >= 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        // View에는 최신 버전만 있으므로 지난 버전은 없는 문서다.
        var row = documents.find(id.substring(0, colon), id.substring(colon + 1), version)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        // 본문 제공 범위를 정하기 전에는 원문 링크만 제공한다.
        return new BriefingDocument(now(), List.of(), new BriefingNewsDetail(news(row), null, Access.LINK_ONLY));
    }

    private static BriefingNews news(BriefingDocuments.Row row) {
        String time = row.publishedAt() == null ? null
                : HOUR_MINUTE.format(row.publishedAt().atZoneSameInstant(SEOUL));
        String originalId = row.originalFilingId() == null ? null : row.source() + ":" + row.originalFilingId();
        return new BriefingNews(row.id(), row.version(), "DISCLOSURE".equals(row.documentType()) ? "공시" : "기사",
                row.publishedDate(), time, row.publisher(), row.title(), row.symbols(), webUrl(row.originalUrl()),
                null, originalId);
    }

    private List<BriefingStock> stocks(List<BriefingNews> items) {
        var symbols = new LinkedHashSet<String>();
        items.forEach(item -> symbols.addAll(item.symbols()));
        var listings = catalog.findUnambiguousActiveListings(symbols);
        return symbols.stream().filter(listings::containsKey)
                .map(symbol -> new BriefingStock(symbol, listings.get(symbol).name(),
                        listings.get(symbol).sectorName(), null, null))
                .toList();
    }

    // 수집한 외부 주소를 화면의 링크로 쓰므로 javascript: 같은 주소는 내보내지 않는다.
    private static String webUrl(String url) {
        if (url == null) return null;
        try {
            var uri = new URI(url);
            boolean web = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            return web && uri.getRawAuthority() != null ? url : null;
        } catch (URISyntaxException invalid) {
            return null;
        }
    }

    private static List<String> words(String q) {
        if (q == null) return List.of();
        if (q.length() > 100 || q.indexOf(0) >= 0) throw badRequest();
        return Arrays.stream(SPACES.split(q.toLowerCase(Locale.ROOT))).filter(word -> !word.isEmpty()).toList();
    }

    private static String cursor(String filter, BriefingDocuments.Row last) {
        String value = String.join("\n", filter, last.publishedDate().toString(),
                Objects.toString(last.publishedAt(), ""), last.id());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static BriefingDocuments.Position position(String cursor, String filter) {
        try {
            String value = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (value.indexOf(0) >= 0 || !value.startsWith(filter + "\n")) throw badRequest();
            String[] last = value.substring(filter.length() + 1).split("\n", -1);
            if (last.length != 3) throw badRequest();
            var date = LocalDate.parse(last[0]);
            checkYear(date);
            var at = last[1].isEmpty() ? null : OffsetDateTime.parse(last[1]);
            if (at != null) checkYear(at.toLocalDate());
            return new BriefingDocuments.Position(date, at, last[2]);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            throw badRequest();
        }
    }

    // DB가 다루지 못하는 연도는 조회 실패가 아니라 잘못된 요청이다.
    private static void checkYear(LocalDate date) {
        if (date != null && (date.getYear() < 1 || date.getYear() > 9999)) throw badRequest();
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(SEOUL).truncatedTo(ChronoUnit.SECONDS);
    }

    private static ResponseStatusException badRequest() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
