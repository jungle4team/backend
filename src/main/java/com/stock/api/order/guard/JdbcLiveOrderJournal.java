package com.stock.api.order.guard;

import com.stock.api.order.execution.ExecutionRecovery.Kind;
import com.stock.api.order.persistence.JdbcLiveInbox;
import com.stock.api.market.model.MarketKey;
import com.stock.api.order.guard.LiveOrderGuard.BuyLimits;
import com.stock.api.order.guard.LiveOrderGuard.Draft;
import com.stock.api.order.guard.LiveOrderSender.*;
import com.stock.api.order.port.OrderGateway.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable domestic limit-order journal. No transaction spans a broker call. */
public final class JdbcLiveOrderJournal implements LiveOrderJournal {
    public record Entry(Draft draft, State state, String brokerBranch, String brokerOrderNo, String rejectionCode) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public JdbcLiveOrderJournal(DataSource source) {
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** The authenticated principal and owned account must come from server-side access checks. */
    public Draft saveDraft(long authenticatedUserId, BrokerAccount ownedAccount, Draft draft) {
        return saveDraft(authenticatedUserId, ownedAccount, draft, LiveOrderPreview.NONE);
    }

    public Draft saveDraft(long authenticatedUserId, BrokerAccount ownedAccount, Draft draft, LiveOrderPreview preview) {
        var order = draft.order();
        if (draft.userId() != authenticatedUserId || !order.key().account().equals(ownedAccount))
            throw new SecurityException("Wrong draft owner or account");
        if (!LiveOrderGuard.validAt(draft, draft.createdAt())) throw new IllegalArgumentException("Invalid trading day");
        Math.multiplyExact(order.limitPrice(), order.quantity());
        return tx.execute(status -> {
            int inserted = db.update("""
                    INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,
                        side,quantity,limit_price,created_at,created_submicro,state,estimated_price,projected_weight_percent,venue)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,'DRAFT',?,?,?) ON CONFLICT DO NOTHING
                    """, draft.id(), authenticatedUserId, ownedAccount.id(), order.key().clientOrderId(),
                    order.tradingDay(), order.symbol(), order.side().name(), order.quantity(), order.limitPrice(),
                    Timestamp.from(draft.createdAt().truncatedTo(ChronoUnit.MICROS)), draft.createdAt().getNano() % 1000,
                    preview.estimatedPrice(), preview.projectedWeightPercent(), order.venue().name());
            if (inserted == 1) {
                event(draft.id(), "DRAFT");
                return draft;
            }
            // A retry cannot extend the original draft lifetime or mutate its terms.
            return find(authenticatedUserId, order.key()).map(Entry::draft).filter(d -> d.order().equals(order))
                    .orElseThrow(() -> new IllegalStateException("Conflicting order key or draft"));
        });
    }

    public Optional<Entry> find(long userId, UUID draftId) {
        return db.query("SELECT * FROM live_orders WHERE action_kind='LIMIT' AND user_id=? AND id=?",
                this::entry, userId, draftId).stream().findFirst();
    }

    public Optional<Entry> find(long userId, Key key) {
        return db.query("SELECT * FROM live_orders WHERE action_kind='LIMIT' AND user_id=? AND account_id=? AND client_order_id=?",
                this::entry, userId, accountId(key), key.clientOrderId()).stream().findFirst();
    }

    private static long accountId(Key key) {
        if (!(key.account() instanceof BrokerAccount account)) throw new SecurityException("Not a broker account");
        return account.id();
    }

    private Entry entry(ResultSet row, int index) throws SQLException {
        var key = new Key(new BrokerAccount(row.getLong("account_id")), row.getObject("client_order_id", UUID.class));
        var order = new LimitOrder(key, row.getString("symbol"), row.getObject("trading_day", LocalDate.class),
                Side.valueOf(row.getString("side")), row.getLong("limit_price"), row.getLong("quantity"),
                MarketKey.Venue.valueOf(row.getString("venue")));
        var created = row.getTimestamp("created_at").toInstant().plusNanos(row.getInt("created_submicro"));
        var draft = new Draft(row.getObject("id", UUID.class), row.getLong("user_id"), order, created);
        return new Entry(draft, State.valueOf(row.getString("state")), row.getString("broker_branch"),
                row.getString("broker_order_no"), row.getString("rejection_code"));
    }

    private Optional<Entry> lock(Key key) {
        return db.query("SELECT * FROM live_orders WHERE action_kind='LIMIT' AND account_id=? AND client_order_id=? FOR UPDATE",
                this::entry, accountId(key), key.clientOrderId()).stream().findFirst();
    }

    void event(UUID id, String type) {
        db.update("INSERT INTO live_order_events(order_id,event_type) VALUES (?,?)", id, type);
        if ("REJECTED".equals(type) || "BLOCKED".equals(type)) {
            db.update("DELETE FROM live_pending_notices WHERE candidate_id=?", id);
            JdbcLiveInbox.append(db, id, Kind.REJECTION, 0);
        }
    }

    /** Configure daily totals, not remaining amounts. Updating a policy never resets usage. */
    public void setBuyLimits(long userId, LocalDate day, long perOrder, long dailyAmount, long dailyOrders,
                             boolean lossLimitReached) {
        if (userId <= 0 || perOrder < 0 || dailyAmount < 0 || dailyOrders < 0)
            throw new IllegalArgumentException("Invalid buy policy");
        tx.executeWithoutResult(status -> db.update("""
                INSERT INTO live_buy_limits(user_id,trading_day,per_order,daily_amount,daily_orders,loss_limit_reached)
                VALUES (?,?,?,?,?,?) ON CONFLICT (user_id,trading_day) DO UPDATE SET
                per_order=excluded.per_order,daily_amount=excluded.daily_amount,
                daily_orders=excluded.daily_orders,loss_limit_reached=excluded.loss_limit_reached
                """, userId, day, perOrder, dailyAmount, dailyOrders, lossLimitReached));
    }

    public void setBuyBlocked(long userId, LocalDate day, String symbol, boolean blocked) {
        tx.executeWithoutResult(status -> {
            if (lockPolicy(userId, day).isEmpty()) throw new IllegalStateException("Missing buy policy");
            if (blocked)
                db.update("INSERT INTO live_buy_blocks(user_id,trading_day,symbol) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                        userId, day, symbol);
            else
                db.update("DELETE FROM live_buy_blocks WHERE user_id=? AND trading_day=? AND symbol=?", userId, day, symbol);
        });
    }

    private Optional<BuyLimits> lockPolicy(long userId, LocalDate day) {
        return db.query("SELECT * FROM live_buy_limits WHERE user_id=? AND trading_day=? FOR UPDATE",
                (rs, n) -> new BuyLimits(rs.getLong("per_order"),
                        Math.max(0, rs.getLong("daily_amount") - rs.getLong("charged_amount")),
                        Math.max(0, rs.getLong("daily_orders") - rs.getLong("charged_orders")),
                        rs.getBoolean("loss_limit_reached")), userId, day).stream().findFirst();
    }

    public BuyLimits buyLimits(long userId, MarketKey key) {
        if (key.venue() == MarketKey.Venue.INTEGRATED) throw new IllegalArgumentException("Not an order venue");
        return tx.execute(status -> limits(userId, key.tradingDay(), key.symbol(), null));
    }

    BuyLimits limits(long userId, LocalDate day, String symbol, UUID exclude) {
        // Reserve via state, not a separate counter. Read usage in a *new* READ COMMITTED
        // statement after acquiring the user/day lock so a preceding claim is visible.
        var policy = lockPolicy(userId, day);
        if (policy.isEmpty()) return new BuyLimits(0, 0, 0, true);
        var p = policy.get();
        // Keep the full limit or market estimate reserved for accepted buys, even after cancellation.
        // Revisions reserve independently. Cancel instructions do not consume another order or amount.
        return db.queryForObject("""
                SELECT coalesce(sum(coalesce(limit_price, market_risk_price)::numeric * quantity),0) AS amount, count(*) AS orders,
                    EXISTS(SELECT 1 FROM live_buy_blocks WHERE user_id=? AND trading_day=? AND symbol=?) AS blocked
                FROM live_orders WHERE user_id=? AND trading_day=? AND side='BUY' AND action_kind<>'CANCEL'
                    AND state NOT IN ('DRAFT','REJECTED') AND id IS DISTINCT FROM ?
                """, (rs, n) -> new BuyLimits(rs.getBoolean("blocked") ? 0 : p.perOrder(),
                Math.max(0, p.dailyRemaining() - rs.getBigDecimal("amount").longValueExact()),
                Math.max(0, p.ordersRemaining() - rs.getLong("orders")), p.lossLimitReached()),
                userId, day, symbol, userId, day, exclude);
    }

    @Override public boolean claim(Draft draft, Instant now) {
        return tx.execute(status -> {
            var order = draft.order();
            var current = lock(order.key());
            if (current.isEmpty() || !current.get().draft().equals(draft)) return false;
            if (current.get().state() != State.DRAFT) {
                event(draft.id(), "DUPLICATE_CLAIM");
                return false;
            }
            if (!LiveOrderGuard.validAt(draft, now)) {
                event(draft.id(), "INVALID_TIME");
                return false;
            }
            if (order.side() == Side.BUY && !limits(draft.userId(), order.tradingDay(), order.symbol(), null)
                    .allows(Math.multiplyExact(order.limitPrice(), order.quantity()))) {
                event(draft.id(), "LIMIT_DENIED");
                return false;
            }
            db.update("UPDATE live_orders SET state='SUBMITTING' WHERE id=?", draft.id());
            event(draft.id(), "SUBMITTING");
            return true;
        });
    }

    private void checkClaim(Draft draft) {
        if (lock(draft.order().key()).filter(e -> e.state() == State.SUBMITTING && e.draft().equals(draft)).isEmpty())
            throw new IllegalStateException("Lost submission claim");
    }

    @Override public void requireClaim(Draft draft) {
        tx.executeWithoutResult(status -> checkClaim(draft));
    }

    @Override public BuyLimits limitsForClaim(Draft draft) {
        return tx.execute(status -> {
            checkClaim(draft);
            var order = draft.order();
            if (order.side() != Side.BUY) throw new IllegalArgumentException("Not a purchase");
            return limits(draft.userId(), order.tradingDay(), order.symbol(), draft.id());
        });
    }

    @Override public void blocked(Key key) {
        finishSubmission(key, State.REJECTED, "BLOCKED");
    }

    @Override public void unknown(Key key) {
        finishSubmission(key, State.UNKNOWN, "UNKNOWN");
    }

    private void finishSubmission(Key key, State next, String type) {
        tx.executeWithoutResult(status -> lock(key).filter(e -> e.state() == State.SUBMITTING).ifPresent(e -> {
            if (next == State.REJECTED && e.brokerOrderNo() != null) throw new IllegalStateException("Already received");
            db.update("UPDATE live_orders SET state=?, rejection_code=? WHERE id=?",
                    next.name(), next == State.REJECTED ? type : null, e.draft().id());
            event(e.draft().id(), type);
        }));
    }

    // A verified POST reply can survive a crash or failure of the subsequent state/event commit.
    // Keep the original reservation and the unique account/day/reference constraint in both phases.
    void bindReceipt(UUID id, String branch, String number) {
        if (db.update("""
                UPDATE live_orders SET broker_branch=?, broker_order_no=?
                WHERE id=? AND state IN ('SUBMITTING','UNKNOWN') AND broker_order_no IS NULL
                """, branch, number, id) != 1) throw new IllegalStateException("Conflicting receipt");
        // Both paths lock the candidate row. Transfer only the verified reference before OPEN
        // can fail, and discard unrelated observations for this candidate in the same commit.
        db.update("""
                WITH pending AS (
                    DELETE FROM live_pending_notices WHERE candidate_id=? RETURNING *
                )
                INSERT INTO live_execution_notices(order_id, receipt_code, event_type, notice_time, quantity, price)
                SELECT candidate_id, receipt_code, event_type, notice_time, quantity, price FROM pending
                WHERE broker_branch=? AND broker_order_no=?
                ON CONFLICT DO NOTHING
                """, id, branch, number);
    }

    void confirmReceipt(UUID id, String branch, String number) {
        tx.executeWithoutResult(status -> {
            if (db.update("""
                    UPDATE live_orders SET state='OPEN'
                    WHERE id=? AND broker_branch=? AND broker_order_no=? AND state IN ('SUBMITTING','UNKNOWN')
                    """, id, branch, number) == 1) event(id, "OPEN");
        });
    }

    @Override public void record(Decision decision) {
        UUID receipt = tx.execute(status -> {
            var current = lock(decision.order().key()).filter(e -> e.draft().order().equals(decision.order()))
                    .orElseThrow(() -> new IllegalStateException("Unknown or changed order"));
            UUID id = current.draft().id();
            boolean pending = current.state() == State.SUBMITTING || current.state() == State.UNKNOWN;
            switch (decision) {
                case Accepted(var order, var branch, var number) -> {
                    if (branch.equals(current.brokerBranch()) && number.equals(current.brokerOrderNo())) return id;
                    if (!pending) throw new IllegalStateException("Conflicting acceptance");
                    bindReceipt(id, branch, number);
                    return id;
                }
                case Rejected(var order, var code) -> {
                    String reason = code.matches("[A-Za-z0-9_-]{1,32}") ? code : "BROKER_REJECTED";
                    if (current.state() == State.REJECTED && reason.equals(current.rejectionCode())) return null;
                    if (!pending || current.brokerOrderNo() != null) throw new IllegalStateException("Conflicting refusal");
                    db.update("UPDATE live_orders SET state='REJECTED',rejection_code=? WHERE id=?", reason, id);
                    event(id, "REJECTED");
                }
            }
            return null;
        });
        if (decision instanceof Accepted accepted)
            confirmReceipt(receipt, accepted.branch(), accepted.orderNumber());
    }
}
