package com.stock.api.order;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.kis.KisOrderHistory.*;
import com.stock.api.kis.KisPeriodProfit;
import com.stock.api.kis.KisPeriodProfit.Trade;
import com.stock.api.kis.KisProfiles;
import java.math.BigDecimal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Profile(KisProfiles.ACCOUNT)
public class TradingHistoryStore {
    record Saved<T>(Instant checkedAt, T data) {}
    record Gap(LocalDate firstDay, LocalDate previous, LocalDate end) {}
    private record Revision(long id, Instant checkedAt) {}
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate named;
    private final KisAccountResolver accounts;

    TradingHistoryStore(JdbcTemplate db, KisAccountResolver accounts) {
        this.db = db;
        this.named = new NamedParameterJdbcTemplate(db);
        this.accounts = accounts;
    }

    // Do not lose an older gap if the server was down longer than the initial backfill window.
    Optional<Gap> newestGap(Binding owner, LocalDate start, LocalDate end) {
        long account = owner.accountId();
        LocalDate allowed = accounts.historyScope(owner, false).firstDay();
        if (end.isBefore(allowed)) return Optional.empty();
        return db.query("""
                WITH bounds AS (
                    SELECT greatest(?::date, least(min(trading_day), ?::date)) AS first_day
                    FROM trading_history_days WHERE broker_account_id = ? AND is_current
                ), missing AS (
                    SELECT first_day, first_day + n AS last_day
                    FROM bounds, generate_series(0, ?::date - first_day) n
                    WHERE NOT EXISTS (
                        SELECT 1 FROM trading_history_days
                        WHERE broker_account_id = ? AND trading_day = first_day + n AND is_current
                    )
                    ORDER BY n DESC LIMIT 1
                )
                SELECT first_day, last_day, (SELECT max(trading_day) FROM trading_history_days
                    WHERE broker_account_id = ? AND is_current AND trading_day < last_day) AS previous
                FROM missing
                """, (rs, i) -> new Gap(rs.getObject("first_day", LocalDate.class),
                        rs.getObject("previous", LocalDate.class), rs.getObject("last_day", LocalDate.class)),
                allowed, start, account, end, account, account).stream().findFirst();
    }

    // Pin the immutable revision ids in one query so a concurrent refresh cannot mix versions.
    private Map<LocalDate, Revision> current(long account, LocalDate from, LocalDate to) {
        var days = new HashMap<LocalDate, Revision>();
        db.query("""
                SELECT trading_day, id, checked_at FROM trading_history_days
                WHERE broker_account_id = ? AND trading_day BETWEEN ? AND ? AND is_current
                """, rs -> {
            days.put(rs.getObject(1, LocalDate.class), new Revision(rs.getLong(2), rs.getTimestamp(3).toInstant()));
        }, account, from, to);
        return days;
    }

    Optional<Saved<List<Entry>>> orders(long account, LocalDate from, LocalDate to, String symbol) {
        return covered(account, from, to, ids -> readOrders(ids, symbol));
    }

    Optional<Saved<KisPeriodProfit>> profits(long account, LocalDate from, LocalDate to, String symbol) {
        return covered(account, from, to, ids -> KisPeriodProfit.fromTrades(readTrades(ids, symbol)));
    }

    public record OrderFills(long buyQuantity, BigDecimal buyAmountKrw, long sellQuantity, BigDecimal sellAmountKrw) {
        public OrderFills plus(OrderFills other) {
            return new OrderFills(Math.addExact(buyQuantity, other.buyQuantity), buyAmountKrw.add(other.buyAmountKrw),
                    Math.addExact(sellQuantity, other.sellQuantity), sellAmountKrw.add(other.sellAmountKrw));
        }

        public boolean agreesWith(KisPeriodProfit.ProfitTotals totals) {
            return buyQuantity == totals.buyQuantity() && sellQuantity == totals.sellQuantity()
                    && buyAmountKrw.compareTo(BigDecimal.valueOf(totals.buyAmountKrw())) == 0
                    && sellAmountKrw.compareTo(BigDecimal.valueOf(totals.sellAmountKrw())) == 0;
        }
    }
    public record DailyActivity(OrderFills fills, KisPeriodProfit.ProfitTotals profits) {}

    public record ReportDay(Instant checkedAt, List<Trade> trades, Map<String, OrderFills> fillsBySymbol) {}

    /** Pin the same revision for both sources. Group receipts before comparing to avoid multiplying trades. */
    Map<LocalDate, ReportDay> reportDays(long account, LocalDate from, LocalDate to) {
        var days = current(account, from, to);
        if (days.isEmpty()) return Map.of();
        var ids = ids(days);
        var fills = new HashMap<Long, Map<String, OrderFills>>();
        named.query("""
                SELECT day_id, symbol, sum(filled_quantity) FILTER (WHERE side='BUY') AS bought,
                       coalesce(sum(filled_amount_krw) FILTER (WHERE side='BUY'), 0) AS paid,
                       sum(filled_quantity) FILTER (WHERE side='SELL') AS sold,
                       coalesce(sum(filled_amount_krw) FILTER (WHERE side='SELL'), 0) AS received
                FROM broker_order_history WHERE day_id IN (:ids) AND filled_quantity > 0
                GROUP BY day_id, symbol
                """, Map.of("ids", ids), rs -> {
            fills.computeIfAbsent(rs.getLong("day_id"), k -> new HashMap<>()).put(rs.getString("symbol"),
                    new OrderFills(rs.getLong("bought"), rs.getBigDecimal("paid"),
                            rs.getLong("sold"), rs.getBigDecimal("received")));
        });
        var trades = readTrades(ids, null).stream().collect(Collectors.groupingBy(Trade::tradingDay));
        var result = new HashMap<LocalDate, ReportDay>();
        days.forEach((day, revision) -> result.put(day, new ReportDay(revision.checkedAt(),
                trades.getOrDefault(day, List.of()), fills.getOrDefault(revision.id(), Map.of()))));
        return result;
    }

    /** 미수집일은 맵에 없다. 주문별 체결 누계와 종목별 실현손익은 각각 집계해 중복 합산을 피한다. */
    public Map<LocalDate, DailyActivity> dailyActivity(long account, LocalDate from, LocalDate to) {
        var result = new HashMap<LocalDate, DailyActivity>();
        reportDays(account, from, to).forEach((day, data) -> {
            var orders = data.fillsBySymbol().values().stream().reduce(OrderFills::plus).orElse(null);
            var rows = data.trades();
            // 체결은 있지만 손익 내역이 전부 빠진 날을 '거래 없음'으로 확정하지 않는다.
            var totals = orders != null && rows.isEmpty() ? null : KisPeriodProfit.fromTrades(rows).totals();
            result.put(day, new DailyActivity(orders, totals));
        });
        return result;
    }

    private <T> Optional<Saved<T>> covered(long account, LocalDate from, LocalDate to, Function<List<Long>, T> read) {
        var days = current(account, from, to);
        if (days.size() != ChronoUnit.DAYS.between(from, to) + 1) return Optional.empty();
        var oldest = days.values().stream().map(Revision::checkedAt).min(Comparator.naturalOrder()).orElseThrow();
        return Optional.of(new Saved<>(oldest, read.apply(ids(days))));
    }

    private static List<Long> ids(Map<LocalDate, Revision> days) {
        return days.values().stream().map(Revision::id).toList();
    }

    private List<Entry> readOrders(List<Long> ids, String symbol) {
        if (ids.isEmpty()) return List.of();
        return named.query("""
                SELECT * FROM broker_order_history
                WHERE day_id IN (:ids) AND (:symbol = '' OR symbol = :symbol)
                ORDER BY ordered_at DESC, order_no, branch
                """, Map.of("ids", ids, "symbol", symbol == null ? "" : symbol), (rs, i) -> {
            String original = rs.getString("original_order_no");
            String branch = rs.getString("branch");
            String venue = rs.getString("venue");
            return new Entry(rs.getString("order_no"), original,
                    original == null ? OrderRole.ORIGINAL : OrderRole.AMEND_OR_CANCEL,
                    rs.getTimestamp("ordered_at").toInstant().atZone(TradingHistorySync.SEOUL).toOffsetDateTime(),
                    rs.getString("symbol"), venue == null ? null : OrderVenue.valueOf(venue),
                    rs.getString("name"), Side.valueOf(rs.getString("side")), rs.getString("order_type"),
                    Status.valueOf(rs.getString("status")), rs.getBigDecimal("order_price_krw"),
                    rs.getLong("quantity"), rs.getLong("filled_quantity"), rs.getLong("remaining_quantity"),
                    rs.getLong("cancelled_quantity"), rs.getLong("rejected_quantity"),
                    rs.getBigDecimal("filled_amount_krw"), rs.getBigDecimal("unfilled_amount_krw"),
                    branch.isEmpty() ? null : branch, rs.getString("division"), null, null, false);
        });
    }

    private List<Trade> readTrades(List<Long> ids, String symbol) {
        if (ids.isEmpty()) return List.of();
        return named.query("""
                SELECT d.trading_day, t.* FROM broker_trade_profits t JOIN trading_history_days d ON d.id = t.day_id
                WHERE day_id IN (:ids) AND (:symbol = '' OR symbol = :symbol)
                ORDER BY d.trading_day DESC, symbol, trade_type, loan_date
                """, Map.of("ids", ids, "symbol", symbol == null ? "" : symbol), (rs, i) ->
                new Trade(rs.getObject("trading_day", LocalDate.class), rs.getString("symbol"),
                        rs.getString("name"), rs.getString("trade_type"), rs.getObject("loan_date", LocalDate.class),
                        rs.getBigDecimal("purchase_price_krw"), rs.getLong("buy_quantity"), rs.getLong("buy_amount_krw"),
                        rs.getBigDecimal("sell_price_krw"), rs.getLong("sell_quantity"), rs.getLong("sell_amount_krw"),
                        rs.getObject("realized_profit_krw", Long.class), rs.getBigDecimal("profit_rate_pct"),
                        rs.getObject("fee_krw", Long.class), rs.getObject("tax_krw", Long.class)));
    }

    @Transactional
    public void save(Binding owner, LocalDate from, LocalDate to, Instant started, Instant fetched,
                     List<Entry> orders, List<Trade> trades) {
        accounts.historyScope(owner, true).require(from);
        var previous = current(owner.accountId(), from, to);
        if (previous.values().stream().anyMatch(day -> day.checkedAt().isAfter(started))) return;
        var oldIds = ids(previous);
        var oldOrders = orderKeys(readOrders(oldIds, null));
        var oldTrades = tradeKeys(readTrades(oldIds, null));
        var newOrders = orderKeys(orders);
        var newTrades = tradeKeys(trades);
        var checked = fetched.atOffset(ZoneOffset.UTC);
        var changed = new HashMap<LocalDate, Long>();
        var unchanged = new ArrayList<Long>();
        for (var day = from; !day.isAfter(to); day = day.plusDays(1)) {
            var last = previous.get(day);
            if (last != null) {
                if (Objects.equals(oldOrders.get(day), newOrders.get(day))
                        && Objects.equals(oldTrades.get(day), newTrades.get(day))) {
                    unchanged.add(last.id());
                    continue;
                }
                db.update("UPDATE trading_history_days SET is_current = false WHERE id = ?", last.id());
            }
            changed.put(day, db.queryForObject("""
                    INSERT INTO trading_history_days (broker_account_id, trading_day, fetched_at, checked_at)
                    VALUES (?, ?, ?, ?) RETURNING id
                    """, Long.class, owner.accountId(), day, checked, checked));
        }
        if (!unchanged.isEmpty()) {
            named.update("UPDATE trading_history_days SET checked_at = :checked WHERE id IN (:ids)",
                    Map.of("checked", checked, "ids", unchanged));
        }
        insertOrders(changed, orders);
        insertTrades(changed, trades);
    }

    // Record equality includes BigDecimal scale. Normalize comparison keys only, preserving the broker rows.
    private static BigDecimal numericKey(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros();
    }

    private static Map<LocalDate, Set<Entry>> orderKeys(List<Entry> rows) {
        return rows.stream().map(o -> new Entry(o.orderNo(), o.originalOrderNo(), o.orderRole(), o.orderedAt(),
                o.symbol(), o.venue(), o.name(), o.side(), o.orderType(), o.status(), numericKey(o.orderPriceKrw()),
                o.quantity(), o.filledQuantity(), o.remainingQuantity(), o.cancelledQuantity(), o.rejectedQuantity(),
                numericKey(o.filledAmountKrw()), numericKey(o.unfilledAmountKrw()), o.branch(), o.division(),
                o.orderId(), o.clientOrderId(), o.cancelable()))
                .collect(Collectors.groupingBy(o -> o.orderedAt().toLocalDate(), Collectors.toSet()));
    }

    private static Map<LocalDate, Set<Trade>> tradeKeys(List<Trade> rows) {
        return rows.stream().map(t -> new Trade(t.tradingDay(), t.symbol(), t.name(), t.tradeType(), t.loanDate(),
                numericKey(t.purchasePriceKrw()), t.buyQuantity(), t.buyAmountKrw(), numericKey(t.sellPriceKrw()),
                t.sellQuantity(), t.sellAmountKrw(), t.realizedProfitKrw(), numericKey(t.profitRatePct()),
                t.feeKrw(), t.taxKrw()))
                .collect(Collectors.groupingBy(Trade::tradingDay, Collectors.toSet()));
    }

    private void insertOrders(Map<LocalDate, Long> changed, List<Entry> orders) {
        var rows = orders.stream().filter(o -> changed.containsKey(o.orderedAt().toLocalDate())).map(o ->
                new Object[]{changed.get(o.orderedAt().toLocalDate()), Objects.toString(o.branch(), ""),
                        o.orderNo(), o.originalOrderNo(), o.orderedAt(), o.symbol(), Objects.toString(o.venue(), null),
                        o.division(), o.name(), o.side().name(), o.orderType(), o.status().name(), o.orderPriceKrw(), o.quantity(),
                        o.filledQuantity(), o.remainingQuantity(), o.cancelledQuantity(), o.rejectedQuantity(),
                        o.filledAmountKrw(), o.unfilledAmountKrw()}).toList();
        if (!rows.isEmpty()) db.batchUpdate("""
                INSERT INTO broker_order_history (day_id, branch, order_no, original_order_no, ordered_at, symbol,
                    venue, division, name, side, order_type, status, order_price_krw, quantity, filled_quantity, remaining_quantity,
                    cancelled_quantity, rejected_quantity, filled_amount_krw, unfilled_amount_krw)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, rows);
    }

    private void insertTrades(Map<LocalDate, Long> changed, List<Trade> trades) {
        var rows = trades.stream().filter(t -> changed.containsKey(t.tradingDay())).map(t ->
                new Object[]{changed.get(t.tradingDay()), t.symbol(), t.name(), t.tradeType(), t.loanDate(),
                        t.purchasePriceKrw(), t.buyQuantity(), t.buyAmountKrw(), t.sellPriceKrw(), t.sellQuantity(),
                        t.sellAmountKrw(), t.realizedProfitKrw(), t.profitRatePct(), t.feeKrw(), t.taxKrw()}).toList();
        if (!rows.isEmpty()) db.batchUpdate("""
                INSERT INTO broker_trade_profits (day_id, symbol, name, trade_type, loan_date, purchase_price_krw,
                    buy_quantity, buy_amount_krw, sell_price_krw, sell_quantity, sell_amount_krw, realized_profit_krw,
                    profit_rate_pct, fee_krw, tax_krw) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, rows);
    }
}
