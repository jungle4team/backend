package com.stock.api.order;

import com.stock.api.kis.KisProfiles;
import com.stock.api.kis.KisOrderHistory;
import com.stock.api.kis.KisReceiptCancels;
import com.stock.api.kis.KisOrderHistory.Entry;
import com.stock.api.kis.KisOrderHistory.OrderVenue;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Resolve only receipts already bound by the live journal. A history read never binds an order. */
@Repository
@Profile(KisProfiles.ACCOUNT)
public class OrderHistoryLinks {
    private record Receipt(String branch, String number) {}
    private record Local(UUID id, UUID clientId, String symbol, String side, String venue, long quantity,
                         BigDecimal limit, String original, String kind, String state, Long remaining,
                         boolean pendingChange) {
        boolean matches(Entry row) {
            return row.venue() != null && venue.equals(row.venue().name()) && symbol.equals(row.symbol())
                    && side.equals(row.side().name()) && quantity == row.quantity()
                    && Objects.equals(original, row.originalOrderNo())
                    && (limit == null || limit.compareTo(row.orderPriceKrw()) == 0)
                    && (!"MARKET".equals(kind) || row.orderPriceKrw().signum() == 0);
        }

        Entry attach(Entry row) {
            if (!matches(row)) return row;

            // Even an accepted change may not yet be reflected by KIS. Do not offer a second
            // change until it is clear which order holds the remaining shares.
            boolean candidate = (row.venue() == OrderVenue.KRX || row.venue() == OrderVenue.NXT && row.receiptCandidate())
                    && original == null && !pendingChange
                    && row.remainingQuantity() > 0 && (row.venue() == OrderVenue.NXT || row.cancelledQuantity() == 0) && row.rejectedQuantity() == 0
                    && row.filledQuantity() == quantity - row.remainingQuantity() - row.cancelledQuantity()
                    && (state.equals("OPEN") || state.equals("PARTIALLY_FILLED"))
                    && (remaining == null ? state.equals("OPEN") && row.remainingQuantity() == quantity
                                          : remaining == row.remainingQuantity());
            return row.linked(id, clientId, candidate);
        }
    }

    /** Historical receipts can repeat on other days. This path never reconciles or offers cancellation. */
    List<Entry> attachPeriod(long user, long account, LocalDate from, LocalDate to, List<Entry> rows) {
        if (rows.isEmpty()) return List.of();
        record DatedReceipt(LocalDate day, String branch, String number) {}
        var mapped = new HashMap<DatedReceipt, Local>();
        db.query("""
                SELECT o.trading_day, o.broker_branch, o.broker_order_no, o.id, o.client_order_id,
                       o.symbol, o.side, o.venue, o.quantity, o.limit_price, o.action_kind, o.state,
                       p.broker_order_no AS original
                FROM live_orders o LEFT JOIN live_orders p ON p.id=o.original_id
                WHERE o.user_id=? AND o.account_id=? AND o.trading_day BETWEEN ? AND ?
                  AND o.broker_order_no IS NOT NULL
                  AND o.state IN ('OPEN','PARTIALLY_FILLED','FILLED','CANCELED','REJECTED')
                """, rs -> {
            var key = new DatedReceipt(rs.getObject("trading_day", LocalDate.class),
                    rs.getString("broker_branch"), rs.getString("broker_order_no"));
            mapped.put(key, new Local(rs.getObject("id", UUID.class), rs.getObject("client_order_id", UUID.class),
                    rs.getString("symbol"), rs.getString("side"), rs.getString("venue"), rs.getLong("quantity"),
                    rs.getBigDecimal("limit_price"), rs.getString("original"), rs.getString("action_kind"),
                    rs.getString("state"), null, false));
        }, user, account, from, to);
        return rows.stream().map(row -> {
            var local = mapped.get(new DatedReceipt(row.orderedAt().toLocalDate(), row.branch(), row.orderNo()));
            return local == null || !local.matches(row) ? row : row.linked(local.id(), local.clientId(), false);
        }).toList();
    }

    private final JdbcTemplate db;

    public OrderHistoryLinks(JdbcTemplate db) {
        this.db = db;
    }

    public KisOrderHistory attach(long user, long account, KisOrderHistory history) {
        if (history.orders().isEmpty()) return history;
        KisReceiptCancels.reconcile(db, user, account, history);
        var mapped = new HashMap<Receipt, Local>();
        db.query("""
                SELECT o.id, o.client_order_id, o.broker_branch, o.broker_order_no, o.symbol, o.side,
                       o.venue, o.quantity, o.limit_price, o.action_kind, o.state, p.broker_order_no AS original,
                       (SELECT remaining FROM live_executions e WHERE e.order_id=o.id
                        ORDER BY sequence_no DESC LIMIT 1) AS remaining,
                       EXISTS (SELECT 1 FROM live_orders c WHERE c.original_id=o.id
                               AND c.state NOT IN ('DRAFT','REJECTED')) AS pending_change
                FROM live_orders o LEFT JOIN live_orders p ON p.id=o.original_id
                WHERE o.user_id=? AND o.account_id=? AND o.trading_day=? AND o.broker_order_no IS NOT NULL
                  -- A stored receipt belongs to the journal even before OPEN commits.
                """, rs -> {
            var key = new Receipt(rs.getString("broker_branch"), rs.getString("broker_order_no"));
            mapped.put(key, new Local(rs.getObject("id", UUID.class), rs.getObject("client_order_id", UUID.class),
                    rs.getString("symbol"), rs.getString("side"), rs.getString("venue"), rs.getLong("quantity"),
                    rs.getBigDecimal("limit_price"), rs.getString("original"), rs.getString("action_kind"),
                    rs.getString("state"), rs.getObject("remaining", Long.class), rs.getBoolean("pending_change")));
        }, user, account, history.date());
        var knownNumbers = new java.util.HashSet<String>();
        for (var receipt : mapped.keySet()) knownNumbers.add(receipt.number());
        var pending = new java.util.HashSet<>(db.queryForList("""
                SELECT original_no FROM live_receipt_cancels WHERE user_id=? AND account_id=? AND trading_day=?
                  AND state IN ('SUBMITTING','UNKNOWN','OPEN')
                """, String.class, user, account, history.date()));
        return new KisOrderHistory(history.date(), history.fetchedAt(), history.orders().stream().map(row -> {
            var local = mapped.get(new Receipt(row.branch(), row.orderNo()));
            // Never reinterpret a local receipt with a conflicting branch as an outside order.
            var linked = local != null ? local.attach(row)
                    : row.linked(null, null, !knownNumbers.contains(row.orderNo()) && row.receiptCandidate());
            return pending.contains(row.orderNo()) ? linked.linked(linked.orderId(), linked.clientOrderId(), false) : linked;
        }).toList());
    }
}
