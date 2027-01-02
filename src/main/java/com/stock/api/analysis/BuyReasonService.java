package com.stock.api.analysis;

import com.stock.api.kis.KisProfiles;
import com.stock.api.order.application.PurchaseReader;
import com.stock.api.order.application.PurchaseReader.Buyer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.*;

@Service
@Profile({KisProfiles.PERSONAL_PURCHASES, "demo & mock-orders & !prod"})
@Transactional
public class BuyReasonService {
    public record PurchaseItem(UUID orderId, String symbol, LocalDate tradingDay, Instant boughtAt, UUID reasonId) {}
    public record PurchaseDetail(UUID orderId, String symbol, LocalDate tradingDay, Instant boughtAt, BuyReason reason) {}
    public record BuyReason(UUID reasonId, UUID orderId, long version, String goal,
                            List<String> tags, String text, Instant createdAt, Instant updatedAt) {}
    public record ReasonVersion(long version, String goal, List<String> tags, String text, Instant savedAt) {}
    public record VersionPage(List<ReasonVersion> items, Long nextBeforeVersion) {}

    private static final int PAGE_SIZE = 10;
    private static final Set<String> GOALS = Set.of("장기 보유", "배당 수익", "단기 매매");
    private static final Set<String> TAGS = Set.of("실적 성장", "주주환원", "업황·테마", "배당", "저평가");

    record Content(String goal, List<String> tags, String text) {
        Content {
            if (tags == null) tags = List.of();
            if ((goal != null && !GOALS.contains(goal)) ||
                    tags.stream().anyMatch(t -> t == null || !TAGS.contains(t))) throw error(BAD_REQUEST);
            tags = tags.stream().distinct().sorted().toList();
            if (text != null) {
                if (text.length() > 300 || text.indexOf(0) >= 0) throw error(BAD_REQUEST);
                text = text.strip();
                if (text.isEmpty()) text = null;
            }
            if (tags.isEmpty() && text == null) throw error(BAD_REQUEST);
        }
    }

    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate named;
    private final PurchaseReader purchases;

    public BuyReasonService(JdbcTemplate db, PurchaseReader purchases) {
        this.db = db;
        this.named = new NamedParameterJdbcTemplate(db);
        this.purchases = purchases;
    }

    public List<PurchaseItem> list(Buyer buyer, String symbol, int limit) {
        if (!symbol.matches("[0-9A-Z]{6}") || limit < 1 || limit > 100) throw error(BAD_REQUEST);
        var orders = purchases.recent(buyer, symbol, limit);
        if (orders.isEmpty()) return List.of();
        Map<UUID, UUID> ids = new HashMap<>();
        named.query(
                "SELECT order_id,id FROM trade_reasons WHERE order_id IN (:orders)",
                Map.of("orders", orders.stream().map(PurchaseReader.Purchase::orderId).toList()),
                rs -> { ids.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)); });
        return orders.stream().map(o -> new PurchaseItem(o.orderId(), o.symbol(), o.tradingDay(),
                o.boughtAt(), ids.get(o.orderId()))).toList();
    }

    public PurchaseDetail detail(Buyer buyer, UUID orderId) {
        var order = purchases.require(buyer, orderId);
        return new PurchaseDetail(order.orderId(), order.symbol(), order.tradingDay(),
                order.boughtAt(), current(order.orderId()).orElse(null));
    }

    public BuyReason create(Buyer buyer, UUID orderId, Content content) {
        UUID root = purchases.require(buyer, orderId).orderId();
        UUID id = UUID.randomUUID();
        int inserted = db.update("""
                INSERT INTO trade_reasons(id,order_id) VALUES (?,?)
                ON CONFLICT (order_id) DO NOTHING
                """, id, root);
        if (inserted == 0) throw error(CONFLICT);
        return append(id, root, 1, content);
    }

    public BuyReason replace(Buyer buyer, UUID id, long expected, Content content) {
        var previous = locked(buyer, id, expected);
        if (Objects.equals(previous.goal(), content.goal()) && previous.tags().equals(content.tags())
                && Objects.equals(previous.text(), content.text())) return previous;
        return append(id, previous.orderId(), expected + 1, content);
    }

    public void delete(Buyer buyer, UUID id, long expected) {
        locked(buyer, id, expected);
        db.update("DELETE FROM trade_reasons WHERE id=?", id);
    }

    public VersionPage versions(Buyer buyer, UUID id, Long beforeVersion) {
        if (beforeVersion != null && beforeVersion < 1) throw error(BAD_REQUEST);
        ownedOrder(buyer, id);
        // Fetch a single lookahead row. The next request excludes the last returned version.
        var rows = db.query("""
                SELECT version,goal,tags,memo,saved_at FROM trade_reason_versions
                WHERE reason_id=? AND version <= ?
                ORDER BY version DESC LIMIT ?
                """, (rs, n) -> new ReasonVersion(rs.getLong(1), rs.getString(2),
                        List.of((String[]) rs.getArray(3).getArray()), rs.getString(4),
                        rs.getTimestamp(5).toInstant()), id,
                beforeVersion == null ? Long.MAX_VALUE : beforeVersion - 1, PAGE_SIZE + 1);
        if (rows.size() <= PAGE_SIZE) return new VersionPage(rows, null);
        return new VersionPage(rows.subList(0, PAGE_SIZE), rows.get(PAGE_SIZE - 1).version());
    }

    private UUID ownedOrder(Buyer buyer, UUID id) {
        UUID root = db.queryForList("SELECT order_id FROM trade_reasons WHERE id=?", UUID.class, id)
                .stream().findFirst().orElseThrow(() -> error(NOT_FOUND));
        return purchases.require(buyer, root).orderId();
    }

    // Check the version in a new statement AFTER acquiring the lock, so a concurrent commit is visible.
    private BuyReason locked(Buyer buyer, UUID id, long expected) {
        if (expected < 1) throw error(BAD_REQUEST);
        UUID root = ownedOrder(buyer, id);
        if (db.queryForList("SELECT id FROM trade_reasons WHERE id=? AND order_id=? FOR UPDATE",
                UUID.class, id, root).isEmpty()) throw error(NOT_FOUND);
        var previous = current(root).orElseThrow(() -> error(NOT_FOUND));
        if (previous.version() != expected) throw error(CONFLICT);
        return previous;
    }

    private BuyReason append(UUID id, UUID orderId, long version, Content content) {
        db.update("""
                INSERT INTO trade_reason_versions(reason_id,version,goal,tags,memo) VALUES (?,?,?,?,?)
                """, id, version, content.goal(), new SqlArrayValue("text", content.tags().toArray()), content.text());
        return current(orderId).orElseThrow();
    }

    private Optional<BuyReason> current(UUID orderId) {
        return db.query("""
                SELECT r.id,v.version,v.goal,v.tags,v.memo,v1.saved_at,v.saved_at
                FROM trade_reasons r
                JOIN trade_reason_versions v1 ON v1.reason_id=r.id AND v1.version=1
                JOIN LATERAL (
                    SELECT * FROM trade_reason_versions WHERE reason_id=r.id ORDER BY version DESC LIMIT 1
                ) v ON true
                WHERE r.order_id=?
                """, (rs, n) -> new BuyReason(rs.getObject(1, UUID.class), orderId, rs.getLong(2),
                        rs.getString(3), List.of((String[]) rs.getArray(4).getArray()), rs.getString(5),
                        rs.getTimestamp(6).toInstant(), rs.getTimestamp(7).toInstant()), orderId)
                .stream().findFirst();
    }

    private static ResponseStatusException error(HttpStatus status) {
        return new ResponseStatusException(status);
    }
}
