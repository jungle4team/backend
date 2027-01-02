package com.stock.api.order.guard;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.kis.KisOrder.*;
import com.stock.api.order.kis.KisOrderAdapter;
import com.stock.api.order.kis.KisOrderTransport.Reference;
import com.stock.api.order.port.OrderGateway.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Market orders and child actions share the limit journal's keys, ownership constraints and risk budget. */
public final class JdbcLiveActions {
    public record Entry(UUID id, long userId, KisOrder command, String symbol, Side side, long riskPrice,
                        Instant createdAt, State state, Reference reference, Reference originalReference,
                        String rejectionCode, LiveOrderPreview preview) {
        @Override public String toString() { return "LiveAction[" + state + "]"; }
    }

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final String BASELINE_CHECKED = "CHANGE_BASELINE_CHECKED";
    private static final String SELECT = """
            SELECT o.*, p.client_order_id AS parent_key, p.broker_branch AS parent_branch,
                   p.broker_order_no AS parent_no
              FROM live_orders o LEFT JOIN live_orders p ON p.id=o.original_id
             WHERE o.user_id=?
            """;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final JdbcLiveOrderJournal limits;

    public JdbcLiveActions(DataSource source) {
        db = new JdbcTemplate(source);
        limits = new JdbcLiveOrderJournal(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Optional<Entry> find(long userId, UUID id) {
        return db.query(SELECT + " AND o.id=?", this::entry, userId, id).stream().findFirst();
    }

    public Optional<Entry> find(long userId, Key key) {
        return byKey(userId, key, false);
    }

    private Optional<Entry> byKey(long userId, Key key, boolean lock) {
        if (!(key.account() instanceof BrokerAccount account)) throw new SecurityException("Real account required");
        return db.query(SELECT + " AND o.account_id=? AND o.client_order_id=?" + (lock ? " FOR UPDATE OF o" : ""),
                this::entry, userId, account.id(), key.clientOrderId()).stream().findFirst();
    }

    private Entry entry(ResultSet rs, int index) throws SQLException {
        var account = new BrokerAccount(rs.getLong("account_id"));
        var key = new Key(account, rs.getObject("client_order_id", UUID.class));
        var day = rs.getObject("trading_day", LocalDate.class);
        long quantity = rs.getLong("quantity");
        var symbol = rs.getString("symbol");
        var side = Side.valueOf(rs.getString("side"));
        var parent = rs.getObject("parent_key", UUID.class);
        var original = parent == null ? null : new Key(account, parent);
        var limit = rs.getObject("limit_price", Long.class);
        Price price = limit == null ? Market.INSTANCE : new Limit(limit);
        KisOrder command = switch (rs.getString("action_kind")) {
            case "LIMIT", "MARKET" -> new Cash(key, day, symbol, side, price, quantity,
                    Venue.valueOf(rs.getString("venue")));
            case "REVISE" -> new Revise(key, day, original, price, quantity);
            case "CANCEL" -> new Cancel(key, day, original, quantity);
            default -> throw new IllegalStateException("Invalid action");
        };
        return new Entry(rs.getObject("id", UUID.class), rs.getLong("user_id"), command, symbol, side,
                limit == null ? rs.getLong("market_risk_price") : limit,
                rs.getTimestamp("created_at").toInstant().plusNanos(rs.getInt("created_submicro")),
                State.valueOf(rs.getString("state")), rs.getString("broker_order_no") == null ? null :
                new Reference(account, day, rs.getString("broker_branch"), rs.getString("broker_order_no")),
                parent == null ? null : new Reference(account, day, rs.getString("parent_branch"), rs.getString("parent_no")),
                rs.getString("rejection_code"), new LiveOrderPreview(rs.getObject("estimated_price", Long.class),
                        rs.getBigDecimal("projected_weight_percent")));
    }

    public Entry draft(long userId, KisOrder command, long riskPrice, Instant now) {
        return draft(userId, command, riskPrice, now, LiveOrderPreview.NONE);
    }

    public Entry draft(long userId, KisOrder command, long riskPrice, Instant now, LiveOrderPreview preview) {
        if (userId <= 0 || !command.tradingDay().equals(now.atZone(SEOUL).toLocalDate()))
            throw new IllegalArgumentException("Invalid principal or trading day");
        if (command instanceof Cancel cancel && cancel.target() != null)
            throw new IllegalArgumentException("Use the receipt cancellation journal");
        if (command instanceof Cash cash && cash.price() instanceof Limit)
            throw new IllegalArgumentException("Use the limit journal");
        Long limit = command instanceof Revise revision && revision.price() instanceof Limit price ? price.won() : null;
        if ((command instanceof Cancel ? riskPrice != 0 : riskPrice <= 0) || (limit != null && limit != riskPrice))
            throw new IllegalArgumentException("Invalid action price");
        Math.multiplyExact(command.quantity(), riskPrice);
        return tx.execute(status -> {
            var existing = find(userId, command.key());
            if (existing.isPresent()) return match(existing.get(), command, riskPrice);
            Entry parent = command instanceof Change change ? parent(userId, change, null).parent() : null;
            var symbol = command instanceof Cash cash ? cash.symbol() : parent.symbol();
            var side = command instanceof Cash cash ? cash.side() : parent.side();
            String kind = command instanceof Cash ? "MARKET" : command instanceof Revise ? "REVISE" : "CANCEL";
            UUID id = UUID.randomUUID();
            int inserted = db.update("""
                    INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,quantity,
                        limit_price,created_at,created_submicro,state,action_kind,original_id,market_risk_price,
                        estimated_price,projected_weight_percent)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,'DRAFT',?,?,?,?,?) ON CONFLICT DO NOTHING
                    """, id, userId, ((BrokerAccount) command.key().account()).id(), command.key().clientOrderId(),
                    command.tradingDay(), symbol, side.name(), command.quantity(), limit,
                    Timestamp.from(now.truncatedTo(ChronoUnit.MICROS)), now.getNano() % 1000, kind,
                    parent == null ? null : parent.id(), limit == null && riskPrice > 0 ? riskPrice : null,
                    preview.estimatedPrice(), preview.projectedWeightPercent());
            if (inserted == 1) limits.event(id, "DRAFT");
            return match(find(userId, command.key()).orElseThrow(() -> new SecurityException("Order unavailable")),
                    command, riskPrice);
        });
    }

    private static Entry match(Entry current, KisOrder command, long riskPrice) {
        if (!command.equals(current.command()) || current.riskPrice() != riskPrice)
            throw new IllegalStateException("Conflicting order key");
        return current;
    }

    private record Balance(Entry parent, long cap, Long canceled) {}

    private Balance parent(long userId, Change change, UUID exclude) {
        var parent = byKey(userId, change.original(), true).orElseThrow(() -> new SecurityException("Unknown parent"));
        Balance balance = balance(parent, exclude);
        if (parent.command().venue() != change.venue() || !parent.command().tradingDay().equals(change.tradingDay()) || balance.cap() < change.quantity())
            throw new IllegalStateException("Insufficient original order balance");
        return balance;
    }

    public long remaining(Entry parent) { return remaining(parent, null); }

    /** A submitting child must not count against its own preflight check. */
    public long remaining(Entry parent, Entry claimed) {
        return tx.execute(status -> {
            if (claimed != null && (!(claimed.command() instanceof Change action)
                    || !action.original().equals(parent.command().key()) || claimed.userId() != parent.userId()
                    || lock(claimed).state() != State.SUBMITTING))
                throw new IllegalStateException("Invalid pending change");
            var current = byKey(parent.userId(), parent.command().key(), true).orElseThrow();
            if (!current.id().equals(parent.id()) || !Objects.equals(current.reference(), parent.reference()))
                throw new IllegalStateException("Original order changed");
            return balance(current, claimed == null ? null : claimed.id()).cap();
        });
    }

    /** Use both the latest confirmed balance and the local cap until the next KIS lookup catches up. */
    private Balance balance(Entry parent, UUID exclude) {
        if (parent.reference() == null || parent.command() instanceof Cancel
                || (parent.state() != State.OPEN && parent.state() != State.PARTIALLY_FILLED))
            return new Balance(parent, 0, null);
        long total = parent.command().quantity();
        record Snapshot(long filled, long remaining, long canceled) {}
        var latest = db.query("""
                SELECT filled,remaining,canceled FROM live_executions WHERE order_id=? ORDER BY sequence_no DESC LIMIT 1
                """, (rs, n) -> new Snapshot(rs.getLong("filled"), rs.getLong("remaining"), rs.getLong("canceled")),
                parent.id());
        if (latest.isEmpty() && parent.state() == State.PARTIALLY_FILLED) return new Balance(parent, 0, null);
        var row = latest.isEmpty() ? new Snapshot(0, total, 0) : latest.getFirst();
        if (row.filled() > total || row.remaining() > total - row.filled()
                || row.canceled() != total - row.filled() - row.remaining()) return new Balance(parent, 0, null);
        long reserved = db.queryForObject("""
                SELECT CASE WHEN bool_or(state IN ('SUBMITTING','UNKNOWN')) THEN ?
                            ELSE greatest(coalesce(sum(quantity),0), max(parent_canceled_before + quantity)) END
                FROM live_orders WHERE original_id=? AND state NOT IN ('DRAFT','REJECTED')
                    AND id IS DISTINCT FROM ?
                """, Long.class, total, parent.id(), exclude);
        // A previous accepted transfer may not be included in the daily row yet.
        long cap = Math.max(0, Math.min(row.remaining(), total - row.filled() - reserved));
        return new Balance(parent, cap, row.canceled() >= reserved ? row.canceled() : null);
    }

    /** Restore only the POST receipt. Leave the reservation and state intact until reconciliation. */
    public Entry restoreReceipt(Entry expected, Reference receipt, Runnable authorize) {
        return tx.execute(status -> {
            var command = expected.command();
            var current = byKey(expected.userId(), command.key(), true).orElseThrow();
            authorize.run();
            if (!(command instanceof Cash) || !expected.equals(current) || current.reference() != null
                    || current.state() != State.UNKNOWN || !receipt.account().equals(command.key().account())
                    || !receipt.tradingDay().equals(command.tradingDay())) throw new IllegalStateException();
            limits.bindReceipt(current.id(), receipt.branch(), receipt.orderNumber());
            limits.event(current.id(), "RECEIPT_RESTORED");
            return find(current.userId(), current.id()).orElseThrow();
        });
    }

    private Entry lock(Entry draft) {
        if (draft.command() instanceof Cash c && c.price() instanceof Limit)
            throw new IllegalArgumentException("Use the limit journal");
        var current = byKey(draft.userId(), draft.command().key(), true).orElseThrow();
        if (!draft.id().equals(current.id()) || !draft.createdAt().equals(current.createdAt())
                || !draft.symbol().equals(current.symbol()) || draft.side() != current.side()
                || !Objects.equals(draft.originalReference(), current.originalReference()))
            throw new IllegalStateException("Draft identity changed");
        return match(current, draft.command(), draft.riskPrice());
    }

    private boolean validAt(Entry draft, Instant now) {
        return !now.isBefore(draft.createdAt()) && now.isBefore(draft.createdAt().plusSeconds(300))
                && draft.command().tradingDay().equals(now.atZone(SEOUL).toLocalDate());
    }

    private boolean permitted(Entry draft) {
        var command = draft.command();
        return draft.side() != Side.BUY || command instanceof Cancel ||
                limits.limits(draft.userId(), command.tradingDay(), draft.symbol(), draft.id())
                        .allows(Math.multiplyExact(command.quantity(), draft.riskPrice()));
    }

    public boolean claim(Entry draft, Instant now) {
        return tx.execute(status -> {
            if (lock(draft).state() != State.DRAFT || !validAt(draft, now)) return false;
            if (draft.command() instanceof Change change) parent(draft.userId(), change, draft.id());
            if (!permitted(draft)) return false;
            db.update("UPDATE live_orders SET state='SUBMITTING' WHERE id=?", draft.id());
            limits.event(draft.id(), "SUBMITTING");
            return true;
        });
    }

    public void requireClaim(Entry draft, Instant now) {
        tx.executeWithoutResult(status -> checkClaim(draft, now));
    }

    private Balance checkClaim(Entry draft, Instant now) {
        if (lock(draft).state() != State.SUBMITTING || !validAt(draft, now))
            throw new IllegalStateException("Action unavailable");
        var balance = draft.command() instanceof Change change ? parent(draft.userId(), change, draft.id()) : null;
        if (!permitted(draft)) throw new IllegalStateException("Action unavailable");
        return balance;
    }

    /** Last pre-POST check. Lock the child and parent before reading the latest confirmed snapshot. */
    public void requireDispatch(Entry draft, Instant now, long possible) {
        tx.executeWithoutResult(status -> {
            var balance = checkClaim(draft, now);
            if (balance == null) return;
            if (possible < draft.command().quantity() || possible > balance.cap())
                throw new IllegalStateException("Invalid change capacity");
            // A lower psbl_qty cannot distinguish fills from outside cancellations.
            Long before = possible == balance.cap() ? balance.canceled() : null;
            // The child row is locked. A checked but unknown baseline must also be write-once.
            int updated = db.update("""
                    UPDATE live_orders AS child SET parent_canceled_before=?
                    WHERE child.id=? AND child.state='SUBMITTING'
                      AND child.parent_canceled_before IS NULL AND child.broker_order_no IS NULL
                      AND NOT EXISTS (SELECT 1 FROM live_order_events
                                      WHERE order_id=child.id AND event_type=?)
                    """, before, draft.id(), BASELINE_CHECKED);
            if (updated != 1) throw new IllegalStateException("Change already dispatched");
            limits.event(draft.id(), BASELINE_CHECKED);
        });
    }

    public void blocked(Entry draft) { finish(draft, "BLOCKED", State.REJECTED); }
    public void unknown(Entry draft) {
        if (draft.command() instanceof Cash cash && cash.price() instanceof Limit)
            limits.unknown(cash.key());
        else finish(draft, "UNKNOWN", State.UNKNOWN);
    }

    private void finish(Entry draft, String reason, State next) {
        tx.executeWithoutResult(status -> {
            var current = lock(draft);
            if (current.state() != State.SUBMITTING) return;
            if (next == State.REJECTED && current.reference() != null) throw new IllegalStateException("Already received");
            db.update("UPDATE live_orders SET state=?, rejection_code=? WHERE id=?",
                    next.name(), next == State.REJECTED ? reason : null, draft.id());
            limits.event(draft.id(), reason);
        });
    }

    public void record(Entry draft, KisOrderAdapter.Result result) {
        if (result == KisOrderAdapter.Unknown.INSTANCE) {
            unknown(draft);
            return;
        }
        tx.executeWithoutResult(status -> {
            var current = lock(draft);
            boolean pending = current.state() == State.SUBMITTING || current.state() == State.UNKNOWN;
            if (result instanceof KisOrderAdapter.Accepted accepted) {
                var ref = Objects.requireNonNull(accepted.reference());
                if (ref.equals(current.reference())) return;
                if (!pending || !ref.account().equals(draft.command().key().account())
                        || !ref.tradingDay().equals(draft.command().tradingDay())
                        || (current.originalReference() != null
                            && ref.orderNumber().equals(current.originalReference().orderNumber())))
                    throw new IllegalStateException("Conflicting broker acceptance");
                limits.bindReceipt(draft.id(), ref.branch(), ref.orderNumber());
            } else if (result instanceof KisOrderAdapter.Rejected rejected) {
                String code = rejected.messageCode();
                String reason = code != null && code.matches("[A-Za-z0-9_-]{1,32}") ? code : "BROKER_REJECTED";
                if (current.state() == State.REJECTED && reason.equals(current.rejectionCode())) return;
                if (!pending || current.reference() != null) throw new IllegalStateException("Conflicting rejection");
                db.update("UPDATE live_orders SET state='REJECTED',rejection_code=? WHERE id=?", reason, draft.id());
                limits.event(draft.id(), "REJECTED");
            } else throw new IllegalArgumentException("Unsupported broker decision");
        });
        if (result instanceof KisOrderAdapter.Accepted(var ref))
            limits.confirmReceipt(draft.id(), ref.branch(), ref.orderNumber());
    }
}
