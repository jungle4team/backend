package com.stock.api.order.execution;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** TTTC0081R may return zero counters for BOTH rows of a full cancellation.
 * Only the complete day's linked rows and two accepted journal receipts can establish the quantity. */
public final class VerifiedCancellations {
    static final VerifiedCancellations NONE = new VerifiedCancellations(Map.of(), java.util.Set.of());
    private final Map<JsonNode, Long> quantities;

    private final java.util.Set<String> unlinked;

    // History can display an unrelated, unproven row as UNKNOWN. It cannot settle a journal entry.
    public boolean unlinkedZeroCounters(JsonNode row) {
        return emptyCounters(row) && unlinked.contains(field(row, "odno"));
    }

    private VerifiedCancellations(Map<JsonNode, Long> quantities, java.util.Set<String> unlinked) {
        this.unlinked = unlinked;
        this.quantities = quantities;
    }

    public KisExecutions.Cancellation forRow(JsonNode row) {
        var reported = KisExecutions.cancellation(row);
        var verified = quantities.get(row);
        return verified == null ? reported : new KisExecutions.Cancellation(verified, true);
    }

    public static VerifiedCancellations resolve(JdbcTemplate db, long accountId, LocalDate day, List<JsonNode> rows) {
        if (db == null || rows.stream().noneMatch(VerifiedCancellations::emptyCounters)) return NONE;
        var byNumber = new HashMap<String, JsonNode>();
        var ambiguous = new HashSet<String>();
        var children = new HashMap<String, Integer>();
        for (var row : rows) {
            String number = field(row, "odno");
            if (byNumber.putIfAbsent(number, row) != null) ambiguous.add(number);
            children.merge(field(row, "orgn_odno"), 1, Integer::sum);
        }
        var verified = new IdentityHashMap<JsonNode, Long>();
        String date = day.format(DateTimeFormatter.BASIC_ISO_DATE);
        db.query("""
                SELECT p.broker_order_no AS parent_no, c.broker_order_no AS child_no, p.broker_branch,
                       p.symbol, p.side, p.quantity, p.limit_price, p.venue
                  FROM live_orders c JOIN live_orders p ON p.id=c.original_id
                   AND p.account_id=c.account_id AND p.user_id=c.user_id AND p.trading_day=c.trading_day
                   AND p.venue=c.venue AND p.symbol=c.symbol AND p.side=c.side AND p.quantity=c.quantity
                   AND p.broker_branch=c.broker_branch
                 WHERE c.account_id=? AND c.trading_day=? AND c.venue='KRX'
                   AND c.action_kind='CANCEL' AND p.action_kind='LIMIT' AND c.parent_canceled_before=0
                   AND c.state IN ('OPEN','CANCELED') AND p.state IN ('OPEN','CANCELED')
                   AND c.broker_order_no<>p.broker_order_no
                   AND NOT EXISTS (SELECT 1 FROM live_execution_notices n
                                   WHERE n.order_id IN (p.id,c.id) AND n.event_type IN ('FILL','REJECTED'))
                   AND NOT EXISTS (SELECT 1 FROM live_orders other WHERE other.original_id=p.id
                                   AND other.id<>c.id AND other.state NOT IN ('DRAFT','REJECTED'))
                UNION ALL
                SELECT original_no, receipt_no, branch, symbol, side, original_qty, price, venue
                  FROM live_receipt_cancels c
                 WHERE account_id=? AND trading_day=? AND state IN ('OPEN','CANCELED')
                   AND branch=receipt_branch AND remaining=original_qty AND quantity=original_qty AND price>0
                   AND NOT EXISTS (SELECT 1 FROM live_orders o JOIN live_execution_notices n ON n.order_id=o.id
                       WHERE o.account_id=c.account_id AND o.client_order_id=c.original_client_id
                         AND n.event_type IN ('FILL','REJECTED'))
                """, rs -> {
            String parentNo = rs.getString("parent_no"), childNo = rs.getString("child_no");
            var parent = byNumber.get(parentNo);
            var child = byNumber.get(childNo);
            if (parent == null || child == null || ambiguous.contains(parentNo) || ambiguous.contains(childNo)
                    || children.getOrDefault(parentNo, 0) != 1 || children.containsKey(childNo)
                    || !parent.hasNonNull("orgn_odno") || !field(parent, "orgn_odno").matches("0*")
                    || !ordered(parent, child) || !parentNo.equals(field(child, "orgn_odno"))
                    || !field(parent, "ord_unpr").matches(rs.getLong("limit_price") + "([.]0+)?")
                    || !zero(child, "ord_unpr")) return;
            long quantity = rs.getLong("quantity");
            String side = "SELL".equals(rs.getString("side")) ? "01" : "02";
            for (var row : List.of(parent, child)) {
                if (!emptyCounters(row) || !rs.getString("venue").equals(field(row, "excg_id_dvsn_cd"))
                        || !date.equals(field(row, "ord_dt"))
                        || !rs.getString("broker_branch").equals(field(row, "ord_gno_brno"))
                        || !rs.getString("symbol").equals(field(row, "pdno"))
                        || !side.equals(field(row, "sll_buy_dvsn_cd"))
                        || !Long.toString(quantity).equals(field(row, "ord_qty"))) return;
            }
            verified.put(parent, quantity);
            verified.put(child, quantity);
        }, accountId, day, accountId, day);
        var unlinked = new HashSet<String>();
        for (var row : rows) {
            if (emptyCounters(row) && !verified.containsKey(row)) unlinked.add(field(row, "odno"));
        }
        if (!unlinked.isEmpty()) {
            unlinked.removeAll(db.queryForList("""
                    SELECT broker_order_no FROM live_orders WHERE account_id=? AND trading_day=?
                    UNION SELECT original_no FROM live_receipt_cancels WHERE account_id=? AND trading_day=?
                      AND state IN ('SUBMITTING','UNKNOWN','OPEN','CANCELED')
                    UNION SELECT receipt_no FROM live_receipt_cancels WHERE account_id=? AND trading_day=?
                    """, String.class, accountId, day, accountId, day, accountId, day));
        }
        return new VerifiedCancellations(verified, unlinked);
    }

    private static boolean ordered(JsonNode parent, JsonNode child) {
        String sent = field(parent, "ord_tmd"), canceled = field(child, "ord_tmd");
        String time = "([01][0-9]|2[0-3])[0-5][0-9][0-5][0-9]";
        return sent.matches(time) && canceled.matches(time) && sent.compareTo(canceled) <= 0;
    }

    private static boolean emptyCounters(JsonNode row) {
        return row.path("cncl_yn").isString() && field(row, "cncl_yn").isEmpty()
                && java.util.Set.of("KRX", "SOR", "NXT").contains(field(row, "excg_id_dvsn_cd")) && "00".equals(field(row, "ord_dvsn_cd"))
                && zero(row, "cncl_cfrm_qty") && zero(row, "tot_ccld_qty") && zero(row, "tot_ccld_amt")
                && zero(row, "rmn_qty") && zero(row, "rjct_qty");
    }

    private static boolean zero(JsonNode row, String key) {
        return field(row, key).matches("0+([.]0+)?");
    }

    private static String field(JsonNode row, String key) {
        return row.path(key).asString("").strip();
    }
}
