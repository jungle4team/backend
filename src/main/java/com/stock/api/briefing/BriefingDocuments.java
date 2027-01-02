package com.stock.api.briefing;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * AI 서버가 제공하는 ai.briefing_documents_v1 View를 읽는 유일한 곳. View의 주인은 AI이며 문서마다 최신 버전 한 행만 있다.
 * 나중에 DB를 나누면 이 클래스만 바꾸도록 백엔드 표와 JOIN하지 않는다.
 */
@Repository
@Profile("!demo & (google | (local & !prod))")
class BriefingDocuments {
    private static final Logger log = LoggerFactory.getLogger(BriefingDocuments.class);
    private static final String ID = "(source || ':' || document_id) COLLATE \"C\"";
    private static final String SELECT = """
            SELECT source, document_id, document_version, document_type, publisher, title, original_url,
                   published_date, published_at, original_filing_id, symbols
            FROM ai.briefing_documents_v1
            """;

    /** 조건이 없는 값은 null이다. */
    record Criteria(String documentType, LocalDate from, LocalDate to) {}

    /** 앞 페이지 마지막 행의 정렬 값. 시각이 없는 행은 publishedAt이 null이다. */
    record Position(LocalDate publishedDate, OffsetDateTime publishedAt, String id) {}

    record Row(String source, String documentId, int version, String documentType, String publisher, String title,
               String originalUrl, LocalDate publishedDate, OffsetDateTime publishedAt, String originalFilingId,
               List<String> symbols) {
        String id() {
            return source + ":" + documentId;
        }
    }

    /** 한 페이지의 행과 조건에 맞는 전체 건수. */
    record Page(List<Row> rows, long total) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate snapshot;

    BriefingDocuments(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        // 목록과 건수를 읽는 사이에 AI가 문서를 바꿔도 두 값이 같은 시점의 자료를 보게 한다.
        snapshot = new TransactionTemplate(transactions);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
    }

    /** 날짜, 시각, id 순서다. 시각이 없는 행은 두 정렬 방향 모두 같은 날짜의 끝에 둔다. */
    Page page(Criteria criteria, boolean ascending, Position after, int limit) {
        var params = new MapSqlParameterSource("limit", limit);
        String matched = where(criteria, params);
        String count = "SELECT count(*) FROM ai.briefing_documents_v1 WHERE " + matched;
        String where = after == null ? matched : matched + " AND " + after(after, ascending, params);
        String direction = ascending ? "ASC" : "DESC";
        String sql = SELECT + " WHERE " + where
                + " ORDER BY published_date " + direction
                + ", published_at " + direction + " NULLS LAST"
                + ", " + ID + " " + direction
                + " LIMIT :limit";
        return read(() -> snapshot.execute(status -> new Page(
                jdbc.query(sql, params, BriefingDocuments::row),
                jdbc.queryForObject(count, params, Long.class))));
    }

    Optional<Row> find(String source, String documentId, int version) {
        var params = new MapSqlParameterSource("source", source)
                .addValue("documentId", documentId).addValue("version", version);
        String sql = SELECT + """
                 WHERE source = :source AND document_id = :documentId AND document_version = :version
                """;
        return read(() -> jdbc.query(sql, params, BriefingDocuments::row)).stream().findFirst();
    }

    private static String where(Criteria criteria, MapSqlParameterSource params) {
        var where = new StringBuilder("TRUE");
        if (criteria.documentType() != null) {
            where.append(" AND document_type = :documentType");
            params.addValue("documentType", criteria.documentType());
        }
        if (criteria.from() != null) {
            where.append(" AND published_date >= :from");
            params.addValue("from", criteria.from());
        }
        if (criteria.to() != null) {
            where.append(" AND published_date <= :to");
            params.addValue("to", criteria.to());
        }
        return where.toString();
    }

    private static String after(Position last, boolean ascending, MapSqlParameterSource params) {
        String next = ascending ? ">" : "<";
        params.addValue("lastDate", last.publishedDate()).addValue("lastId", last.id());
        String laterId = ID + " " + next + " :lastId";
        String sameDate;
        if (last.publishedAt() == null) {
            sameDate = "published_at IS NULL AND " + laterId;
        } else {
            params.addValue("lastAt", last.publishedAt());
            sameDate = "published_at IS NULL OR published_at " + next + " :lastAt"
                    + " OR (published_at = :lastAt AND " + laterId + ")";
        }
        return "(published_date " + next + " :lastDate OR (published_date = :lastDate AND (" + sameDate + ")))";
    }

    private static Row row(ResultSet rs, int index) throws SQLException {
        Array symbols = rs.getArray("symbols");
        // text[] NOT NULL은 배열 안의 NULL까지 막지 않는다.
        List<String> codes = symbols == null ? List.of()
                : Arrays.stream((String[]) symbols.getArray()).filter(Objects::nonNull).toList();
        return new Row(rs.getString("source"), rs.getString("document_id"), rs.getInt("document_version"),
                rs.getString("document_type"), rs.getString("publisher"), rs.getString("title"),
                rs.getString("original_url"), rs.getObject("published_date", LocalDate.class),
                rs.getObject("published_at", OffsetDateTime.class), rs.getString("original_filing_id"),
                codes);
    }

    // View가 아직 없거나 권한이 없는 상태를 빈 목록이나 내부 오류로 보이지 않게 한다.
    private static <T> T read(Supplier<T> query) {
        try {
            return query.get();
        } catch (DataAccessException | TransactionException failure) {
            var cause = failure.getMostSpecificCause();
            log.warn("ai.briefing_documents_v1 read failed ({}, SQLSTATE {})", cause.getClass().getSimpleName(),
                    cause instanceof SQLException sql ? sql.getSQLState() : "none");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
