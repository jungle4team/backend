package com.stock.api.kis;

import com.stock.api.auth.LiveOrderController.*;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.NxtAfterMarket;
import com.stock.api.order.OrderHistoryLinks;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.guard.LiveOrderGuard.Mode;
import com.stock.api.order.guard.OrderBlock;
import com.stock.api.order.guard.OrderBlock.Reason;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.kis.KisOrderAdapter;
import com.stock.api.order.kis.KisOrderTransport.CancelTarget;
import com.stock.api.order.kis.KisOrderTransport.Reference;
import com.stock.api.order.port.OrderGateway.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/** NXT and outside receipts have no locally changeable KRX parent. Keep their cancellation
 * claims separate from purchases, fills and daily spending. A history read never creates an order. */
public final class KisReceiptCancels {
    private record Saved(Status status, Reference original, CancelTarget target) {}
    private final JdbcTemplate db;
    private final KisAuthenticatedClient reads;
    private final Server server;
    private final OrderHistoryLinks links;

    public KisReceiptCancels(DataSource source, KisAuthenticatedClient reads, Server server) {
        db = new JdbcTemplate(source);
        links = new OrderHistoryLinks(db);
        this.reads = reads;
        this.server = server;
    }

    private Saved row(ResultSet rs, int index) throws SQLException {
        long account = rs.getLong("account_id");
        var terms = new Terms(rs.getObject("client_order_id", UUID.class), rs.getObject("trading_day", LocalDate.class),
                Kind.CANCEL, rs.getString("symbol"), Side.valueOf(rs.getString("side")), rs.getLong("quantity"), null,
                rs.getObject("original_client_id", UUID.class), Route.valueOf(rs.getString("venue")), rs.getString("original_no"));
        var review = new Review(rs.getObject("id", UUID.class), account, terms, 0,
                rs.getTimestamp("created_at").toInstant().plusSeconds(300), null, null, null);
        return new Saved(new Status(review, State.valueOf(rs.getString("state"))),
                new Reference(new BrokerAccount(account), terms.tradingDay(), rs.getString("branch"), terms.originalOrderNo()),
                new CancelTarget(terms.venue().name(), terms.symbol(), terms.side(), rs.getLong("price"),
                        rs.getLong("original_qty"), rs.getLong("remaining"), rs.getLong("filled")));
    }

    private static final String SELECT = "SELECT * FROM live_receipt_cancels WHERE user_id=? AND account_id=? AND ";

    public Optional<Status> byClient(long user, long account, UUID client) {
        return db.query(SELECT + "client_order_id=?", this::row, user, account, client).stream().findFirst().map(Saved::status);
    }

    private Optional<Saved> load(long user, long account, UUID id) {
        return db.query(SELECT + "id=?", this::row, user, account, id).stream().findFirst();
    }

    public Optional<Status> find(long user, long account, UUID id, boolean refresh) {
        return load(user, account, id).map(saved -> {
            if (refresh && saved.status().state() == State.OPEN) {
                var scope = new Scope(new BrokerAccount(account), saved.original().tradingDay());
                try (var lease = RecoveryLease.acquire(db.getDataSource(), scope, RecoveryLease.Trigger.DIRECT)) {
                    var history = reads.executeRead(user, account, new KisReadRequest.DailyOrders(scope.day()));
                    if (scope.day().equals(history.date()))
                        lease.apply(scope, () -> reconcile(db, user, account, history));
                } catch (RecoveryLease.Busy busy) {
                    // Return the persisted status while another worker checks the same account/day.
                }
                return load(user, account, id).orElseThrow().status();
            }
            return saved.status();
        });
    }

    private void authorize(KisLiveOrders.Policy policy, long user, BrokerAccount account, Terms terms) {
        if (policy.mode() != Mode.LIVE || !policy.manualLimits() || policy.currentUserId() != user
                || policy.tradingLocked(user, account)) throw new SecurityException();
        if (!LocalDate.now(server.clock().withZone(KisOrderHistory.SEOUL)).equals(terms.tradingDay()))
            throw new OrderBlock(Reason.DRAFT_EXPIRED);
    }

    private KisOrderHistory.Entry verify(KisLiveOrders.Policy policy, long user, BrokerAccount account, Terms terms) {
        authorize(policy, user, account, terms);
        if (terms.kind() != Kind.CANCEL || terms.limitPrice() != null || terms.quantity() <= 0
                || terms.originalOrderNo() == null || !terms.originalOrderNo().matches("[0-9]{10}"))
            throw new OrderBlock(Reason.REVIEW_MISMATCH);
        var daily = reads.executeRead(user, account.id(), new KisReadRequest.DailyOrders(terms.tradingDay()));
        var rows = links.attach(user, account.id(), daily).orders();
        var row = rows.stream().filter(r -> terms.originalOrderNo().equals(r.orderNo())).findFirst()
                .orElseThrow(() -> new OrderBlock(Reason.ORDER_STATE_CHANGED));
        if (!row.cancelable() || !row.receiptCandidate() || !row.venue().name().equals(terms.venue().name())
                || !row.symbol().equals(terms.symbol()) || !row.side().name().equals(terms.side().name())
                || !Objects.equals(row.clientOrderId(), terms.originalClientOrderId())
                || row.clientOrderId() != null && terms.venue() != Route.NXT
                || terms.quantity() > row.remainingQuantity()) throw new OrderBlock(Reason.REVIEW_MISMATCH);
        authorize(policy, user, account, terms);
        return row;
    }

    private static CancelTarget target(KisOrderHistory.Entry row) {
        return new CancelTarget(row.venue().name(), row.symbol(), Side.valueOf(row.side().name()),
                row.orderPriceKrw().longValueExact(), row.quantity(), row.remainingQuantity(), row.filledQuantity());
    }

    public Status draft(KisLiveOrders.Policy policy, long accountId, Terms terms) {
        long user = policy.currentUserId();
        var account = new BrokerAccount(accountId);
        var row = verify(policy, user, account, terms);
        var now = server.clock().instant().truncatedTo(ChronoUnit.MICROS);
        db.update("""
                INSERT INTO live_receipt_cancels(id,user_id,account_id,trading_day,client_order_id,original_client_id,
                    original_no,branch,venue,symbol,side,price,original_qty,remaining,filled,quantity,created_at,state)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'DRAFT') ON CONFLICT(account_id,client_order_id) DO NOTHING
                """, UUID.randomUUID(), user, accountId, terms.tradingDay(), terms.clientOrderId(), row.clientOrderId(),
                row.orderNo(), row.branch(), row.venue().name(), row.symbol(), row.side().name(), target(row).price(),
                row.quantity(), row.remainingQuantity(), row.filledQuantity(), terms.quantity(), Timestamp.from(now));
        var status = byClient(user, accountId, terms.clientOrderId()).orElseThrow();
        if (!terms.equals(status.review().terms())) throw new OrderBlock(Reason.REVIEW_MISMATCH);
        return status;
    }

    private void claim(UUID id) {
        try {
            if (db.update("UPDATE live_receipt_cancels SET state='SUBMITTING' WHERE id=? AND state='DRAFT'", id) != 1)
                throw new OrderBlock(Reason.ORDER_STATE_CHANGED);
        } catch (DuplicateKeyException pending) {
            throw new OrderBlock(Reason.ORDER_STATE_CHANGED);
        }
    }

    private void finish(UUID id, State state, Reference receipt) {
        if (db.update("""
                UPDATE live_receipt_cancels SET state=?,receipt_no=?,receipt_branch=?
                 WHERE id=? AND state='SUBMITTING'
                """, state.name(), receipt == null ? null : receipt.orderNumber(),
                receipt == null ? null : receipt.branch(), id) != 1) throw new IllegalStateException();
    }

    public Status submit(KisLiveOrders.Policy policy, long accountId, UUID id, Confirmation input) {
        long user = policy.currentUserId();
        var saved = load(user, accountId, id).orElseThrow(SecurityException::new);
        var review = saved.status().review();
        if (saved.status().state() != State.DRAFT) throw new OrderBlock(Reason.ORDER_STATE_CHANGED);
        if (!input.confirmed() || !review.equals(input.review())) throw new OrderBlock(Reason.REVIEW_MISMATCH);
        var account = saved.original().account();
        var terms = review.terms();
        if (!server.clock().instant().isBefore(review.expiresAt())) throw new OrderBlock(Reason.DRAFT_EXPIRED);
        var current = verify(policy, user, account, terms);
        if (!current.branch().equals(saved.original().branch()) || !target(current).equals(saved.target()))
            throw new OrderBlock(Reason.ORDER_STATE_CHANGED);

        // SOR is a routing instruction, not a quote feed. Use the active session only for the clock gate.
        boolean nxt = terms.venue() == Route.NXT || terms.venue() == Route.SOR && NxtAfterMarket.active(server.clock().instant());
        var key = new MarketKey(terms.symbol(), nxt ? MarketKey.Venue.NXT : MarketKey.Venue.KRX, terms.tradingDay());
        var window = policy.prepareCancellation(user, account, key).get();
        var parent = new Key(account, current.clientOrderId() == null ? id : current.clientOrderId());
        var command = new KisOrder.Cancel(new Key(account, terms.clientOrderId()), terms.tradingDay(),
                parent, terms.quantity(), saved.target());
        claim(id);
        class Gate {
            boolean handedOff;
            void check(long possible) {
                authorize(policy, user, account, terms);
                var now = server.clock().instant();
                if (!now.isBefore(review.expiresAt())) throw new OrderBlock(Reason.DRAFT_EXPIRED);
                if (!key.equals(window.key()) || !now.isBefore(window.sessionEnd()) || now.isBefore(window.sampledAt())
                        || Duration.between(window.sampledAt(), now).compareTo(server.maxAge()) >= 0)
                    throw new OrderBlock(Reason.CANCEL_SESSION_UNAVAILABLE);
                if (possible != saved.target().remaining()) throw new OrderBlock(Reason.CHANGE_CAPACITY_UNAVAILABLE);
                handedOff = true;
            }
        }
        var gate = new Gate();
        try {
            var result = server.channels().dispatchClaimed(user, command, saved.original(), current.remainingQuantity(),
                    () -> gate::check);
            if (result instanceof KisOrderAdapter.Accepted accepted) finish(id, State.OPEN, accepted.reference());
            else if (result instanceof KisOrderAdapter.Rejected) finish(id, State.REJECTED, null);
            else throw new OutcomeUnknown(null);
        } catch (RuntimeException failure) {
            boolean unknown = gate.handedOff && !(failure instanceof NotDispatched);
            try {
                finish(id, unknown ? State.UNKNOWN : State.REJECTED, null);
            } catch (RuntimeException unavailable) {
                throw new OutcomeUnknown(null);
            }
            if (unknown) throw new OutcomeUnknown(null);
            throw failure;
        }
        return load(user, accountId, id).orElseThrow().status();
    }

    /** A successful POST proves acceptance only. Match both rows of the broker's day before closing. */
    public static void reconcile(JdbcTemplate db, long user, long account, KisOrderHistory history) {
        var rows = new HashMap<String, KisOrderHistory.Entry>();
        for (var row : history.orders()) {
            if (rows.putIfAbsent(row.orderNo(), row) != null) return;
        }
        for (var child : history.orders()) {
            var parent = rows.get(child.originalOrderNo());
            if (parent == null || parent.originalOrderNo() != null || parent.venue() == null
                    || parent.venue() != child.venue() || !parent.symbol().equals(child.symbol())
                    || parent.side() != child.side() || child.orderedAt().isBefore(parent.orderedAt())
                    || child.orderPriceKrw().signum() != 0 || child.remainingQuantity() != 0
                    || child.filledQuantity() != 0) continue;
            State terminal;
            if (child.status() == KisOrderHistory.Status.CANCELLED && child.cancelledQuantity() == child.quantity()
                    && child.rejectedQuantity() == 0 && parent.cancelledQuantity() >= child.quantity()
                    && parent.quantity() - parent.filledQuantity() - parent.remainingQuantity() == parent.cancelledQuantity()
                    && parent.rejectedQuantity() == 0) terminal = State.CANCELED;
            else if (child.status() == KisOrderHistory.Status.REJECTED && child.rejectedQuantity() == child.quantity()
                    && child.cancelledQuantity() == 0) terminal = State.REJECTED;
            else continue;
            db.update("""
                    UPDATE live_receipt_cancels SET state=?
                    WHERE user_id=? AND account_id=? AND trading_day=? AND state='OPEN'
                      AND original_no=? AND branch=? AND receipt_no=? AND receipt_branch=?
                      AND symbol=? AND side=? AND venue=? AND price=? AND original_qty=? AND quantity=?
                      AND ? >= filled AND ? <= remaining
                      AND (? = 'REJECTED' OR ? >= original_qty - remaining - filled + quantity)
                    """, terminal.name(), user, account, history.date(), parent.orderNo(), parent.branch(),
                    child.orderNo(), child.branch(), parent.symbol(), parent.side().name(), parent.venue().name(),
                    parent.orderPriceKrw(), parent.quantity(), child.quantity(), parent.filledQuantity(),
                    parent.remainingQuantity(), terminal.name(), parent.cancelledQuantity());
        }
    }
}
