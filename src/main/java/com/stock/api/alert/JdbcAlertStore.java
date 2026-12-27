package com.stock.api.alert;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.order.port.OrderGateway.Rejection;
import com.stock.api.order.port.OrderGateway.Side;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.alert.AlertRoom.*;
import static org.springframework.http.HttpStatus.*;

/** Bound once at bootstrap. Never retain a connection while waiting for playback or the order engine. */
final class JdbcAlertStore {
    record Saved(UUID id, UUID orderId, Rule rule, Status status) {}
    private static final String SCOPE = """
            user_id=:user AND scope_id=:scope AND room_id=:room AND audience=:audience AND trading_day=:day
            """;
    private final NamedParameterJdbcTemplate db;
    private final TransactionTemplate transaction;
    private final Map<String, Object> identity;

    JdbcAlertStore(DataSource source, long user, long scope, UUID room, String audience, LocalDate day) {
        db = new NamedParameterJdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        // The reservation claim MUST commit before the engine is called, even inside an outer transaction.
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        identity = Map.of("user", user, "scope", scope, "room", room, "audience", audience, "day", day);
    }

    private MapSqlParameterSource params() { return new MapSqlParameterSource(identity); }

    List<Saved> restore() {
        return db.query("SELECT * FROM alert_watches WHERE " + SCOPE + " ORDER BY seq", identity, (r, i) -> {
            var side = r.getString("side");
            var plan = side == null ? null : new Reservation(Side.valueOf(side),
                    r.getLong("limit_price"), r.getLong("quantity"));
            var rule = new Rule(r.getString("symbol"), Venue.valueOf(r.getString("venue")),
                    Condition.valueOf(r.getString("condition")), r.getObject("target_price", Long.class),
                    r.getObject("reference_price", Long.class), r.getBigDecimal("drop_percent"), plan);
            return new Saved(r.getObject("id", UUID.class), r.getObject("order_id", UUID.class),
                    rule, Status.valueOf(r.getString("status")));
        });
    }

    void save(UUID id, UUID orderId, Rule rule) {
        Reservation plan = rule.reservation();
        var values = params().addValue("id", id).addValue("order", orderId)
                .addValue("symbol", rule.symbol()).addValue("venue", rule.venue().name())
                .addValue("condition", rule.condition().name()).addValue("target", rule.targetPrice())
                .addValue("reference", rule.referencePrice()).addValue("drop", rule.dropPercent())
                .addValue("side", plan == null ? null : plan.side().name())
                .addValue("price", plan == null ? null : plan.limitPrice())
                .addValue("quantity", plan == null ? null : plan.quantity());
        try {
            transaction.executeWithoutResult(tx -> db.update("""
                    INSERT INTO alert_watches (user_id,scope_id,room_id,audience,trading_day,id,order_id,
                        symbol,venue,condition,target_price,reference_price,drop_percent,side,limit_price,quantity,status)
                    VALUES (:user,:scope,:room,:audience,:day,:id,:order,:symbol,:venue,:condition,
                        :target,:reference,:drop,:side,:price,:quantity,'ACTIVE')
                    """, values));
        } catch (DuplicateKeyException duplicate) {
            throw new ResponseStatusException(CONFLICT);
        }
    }

    private boolean transition(UUID id, Status from, Status to) {
        return db.update("UPDATE alert_watches SET status=:next WHERE " + SCOPE + " AND id=:id AND status=:prior",
                params().addValue("id", id).addValue("next", to.name()).addValue("prior", from.name())) == 1;
    }

    void change(UUID id, Status from, Status to) {
        transaction.executeWithoutResult(tx -> {
            if (!transition(id, from, to)) throw new ResponseStatusException(CONFLICT);
        });
    }

    boolean claim(Notice price) {
        return Boolean.TRUE.equals(transaction.execute(tx -> {
            if (!transition(price.alertId(), Status.ACTIVE, Status.TRIGGERED)) return false;
            insert(price);
            return true;
        }));
    }

    void receipt(UUID id, Status next, List<Notice> events) {
        if (id == null && events.isEmpty()) return;
        transaction.executeWithoutResult(tx -> {
            if (id != null) db.update("UPDATE alert_watches SET status=:next WHERE " + SCOPE
                    + " AND id=:id AND side IS NOT NULL AND status IN ('TRIGGERED','OPEN')",
                    params().addValue("id", id).addValue("next", next.name()));
            events.forEach(this::insert);
        });
    }

    private void insert(Notice n) {
        db.update("""
                INSERT INTO alert_notices (user_id,scope_id,room_id,audience,trading_day,id,kind,symbol,
                    alert_id,order_id,execution_id,price,quantity,reason,event_at)
                VALUES (:user,:scope,:room,:audience,:day,:id,:kind,:symbol,:alert,:order,:execution,
                    :price,:quantity,:reason,:at) ON CONFLICT DO NOTHING
                """, params().addValue("id", n.id()).addValue("kind", n.kind().name()).addValue("symbol", n.symbol())
                .addValue("alert", n.alertId()).addValue("order", n.orderId()).addValue("execution", n.executionId())
                .addValue("price", n.price()).addValue("quantity", n.quantity())
                .addValue("reason", n.reason() == null ? null : n.reason().name()).addValue("at", Timestamp.from(n.at())));
    }

    private static final RowMapper<Notice> NOTICE = (r, i) -> {
        var reason = r.getString("reason");
        var read = r.getTimestamp("read_at");
        return new Notice(r.getObject("id", UUID.class), Kind.valueOf(r.getString("kind")), r.getString("symbol"),
                r.getObject("alert_id", UUID.class), r.getObject("order_id", UUID.class), r.getString("execution_id"),
                r.getObject("price", Long.class), r.getObject("quantity", Long.class),
                reason == null ? null : Rejection.valueOf(reason), r.getTimestamp("event_at").toInstant(),
                read == null ? null : read.toInstant());
    };

    List<Notice> inbox() {
        return db.query("SELECT * FROM alert_notices WHERE " + SCOPE + " ORDER BY seq DESC", identity, NOTICE);
    }

    Notice read(UUID id, Instant now) {
        return transaction.execute(tx -> db.query("UPDATE alert_notices SET read_at=COALESCE(read_at,GREATEST(event_at,:at)) WHERE "
                + SCOPE + " AND id=:id RETURNING *", params().addValue("id", id).addValue("at", Timestamp.from(now)), NOTICE)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND)));
    }
}
