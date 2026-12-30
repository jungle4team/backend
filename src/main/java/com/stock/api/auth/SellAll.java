package com.stock.api.auth;

import com.stock.api.auth.LiveOrderController.Kind;
import com.stock.api.auth.LiveOrderController.Route;
import com.stock.api.auth.LiveOrderController.Terms;
import com.stock.api.kis.KisAuthenticatedClient;
import com.stock.api.kis.KisOrderHistory;
import com.stock.api.kis.KisReadRequest;
import com.stock.api.market.model.StockSymbol;
import com.stock.api.order.OrderHistoryLinks;
import com.stock.api.order.guard.OrderBlock;
import com.stock.api.order.guard.OrderBlock.Reason;
import com.stock.api.order.port.OrderGateway.Side;
import jakarta.validation.constraints.*;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** A snapshot never authorizes a later trade. Each explicit confirmation concerns one order only. */
public final class SellAll {
    public enum Step { REVIEW_CANCEL, WAIT_FOR_CANCEL, REVIEW_SELL, WAIT_FOR_SELL, CHECK_REQUIRED, NO_POSITION, LOCKED }
    public record Plan(long accountId, LocalDate tradingDay, String symbol, long heldQuantity, long sellableQuantity,
                       List<KisOrderHistory.Entry> pendingSells, Step step) {}
    public record Intent(@NotNull UUID clientOrderId, @NotNull LocalDate tradingDay,
                         @NotNull @Pattern(regexp="[0-9A-Z]{6}") String symbol, @NotNull Kind kind,
                         @NotNull Route venue, @Positive long expectedQuantity, @Positive Long limitPrice,
                         @Pattern(regexp="[0-9]{10}") String originalOrderNo) {}

    private final JdbcTemplate db;
    private final OrderHistoryLinks links;
    private final KisAuthenticatedClient reads;
    private final Clock clock;

    SellAll(DataSource source, KisAuthenticatedClient reads, Clock clock) {
        this.db = new JdbcTemplate(source);
        this.links = new OrderHistoryLinks(db);
        this.reads = reads;
        this.clock = clock.withZone(ZoneId.of("Asia/Seoul"));
    }

    Plan read(long user, long account, String symbol) {
        if (!StockSymbol.valid(symbol)) throw new IllegalArgumentException();
        var day = LocalDate.now(clock);
        var history = reads.executeRead(user, account, new KisReadRequest.DailyOrders(day));
        var matching = links.attach(user, account, history).orders().stream()
                .filter(row -> symbol.equals(row.symbol())).toList();
        boolean uncertain = matching.stream().anyMatch(row -> row.status() == KisOrderHistory.Status.UNKNOWN);
        var rows = matching.stream().filter(row -> row.remainingQuantity() > 0).toList();
        var sells = rows.stream().filter(row -> row.side() == KisOrderHistory.Side.SELL).toList();
        var balance = reads.executeRead(user, account, new KisReadRequest.Balance());
        long held = balance.holdings().stream().filter(h -> symbol.equals(h.symbol()))
                .mapToLong(h -> h.quantity()).reduce(0L, Math::addExact);
        long sellable = held == 0 ? 0 : reads.executeRead(user, account,
                new KisReadRequest.SellableQuantity(symbol)).sellableQuantity();
        if (!day.equals(LocalDate.now(clock)) || !day.equals(history.date()))
            throw new OrderBlock(Reason.DRAFT_EXPIRED);

        // The broker may not yet list a submitted order. Never infer a cancellation from missing rows.
        var active = db.queryForList("""
                SELECT CASE WHEN state IN ('UNKNOWN','SUBMITTING') THEN 'UNCERTAIN'
                            WHEN action_kind='CANCEL' THEN 'CANCEL'
                            WHEN sell_all THEN 'SELL_ALL'
                            WHEN side='BUY' OR action_kind='REVISE' THEN 'OTHER'
                            ELSE 'SELL' END
                  FROM live_orders WHERE user_id=? AND account_id=? AND trading_day=? AND symbol=?
                    AND state IN ('SUBMITTING','UNKNOWN','OPEN','PARTIALLY_FILLED')
                UNION ALL
                SELECT CASE WHEN state='OPEN' THEN 'CANCEL' ELSE 'UNCERTAIN' END
                  FROM live_receipt_cancels WHERE user_id=? AND account_id=? AND trading_day=? AND symbol=?
                    AND state IN ('SUBMITTING','UNKNOWN','OPEN')
                """, String.class, user, account, day, symbol, user, account, day, symbol);
        Step step;
        if (uncertain || active.contains("UNCERTAIN")) step = Step.CHECK_REQUIRED;
        else if (active.contains("CANCEL")) step = Step.WAIT_FOR_CANCEL;
        else if (active.contains("SELL_ALL")) step = Step.WAIT_FOR_SELL;
        else if (active.contains("OTHER") || rows.size() != sells.size() || sellable > held)
            step = Step.CHECK_REQUIRED;
        else if (!sells.isEmpty()) step = sells.stream().anyMatch(KisOrderHistory.Entry::cancelable)
                ? Step.REVIEW_CANCEL : Step.CHECK_REQUIRED;
        else if (!active.isEmpty() || held != sellable) step = Step.CHECK_REQUIRED;
        else step = held == 0 ? Step.NO_POSITION : Step.REVIEW_SELL;
        return new Plan(account, day, symbol, held, sellable, sells, step);
    }

    Terms next(Plan plan, Intent input) {
        if (!input.tradingDay().equals(plan.tradingDay())) throw new OrderBlock(Reason.DRAFT_EXPIRED);
        if (!input.symbol().equals(plan.symbol())) throw new OrderBlock(Reason.REVIEW_MISMATCH);
        if (input.kind() == Kind.CANCEL) {
            if (plan.step() != Step.REVIEW_CANCEL || input.limitPrice() != null || input.originalOrderNo() == null)
                throw new OrderBlock(Reason.ORDER_STATE_CHANGED);
            var row = plan.pendingSells().stream().filter(r -> r.cancelable()
                    && input.originalOrderNo().equals(r.orderNo()) && r.venue() != null
                    && input.venue().name().equals(r.venue().name()) && input.expectedQuantity() == r.remainingQuantity())
                    .findFirst().orElseThrow(() -> new OrderBlock(Reason.REVIEW_MISMATCH));
            return new Terms(input.clientOrderId(), plan.tradingDay(), Kind.CANCEL, plan.symbol(), Side.SELL,
                    row.remainingQuantity(), null, row.clientOrderId(), input.venue(), row.orderNo());
        }
        if (input.originalOrderNo() != null || input.kind() != Kind.LIMIT && input.kind() != Kind.MARKET
                || (input.kind() == Kind.LIMIT) != (input.limitPrice() != null))
            throw new OrderBlock(Reason.REVIEW_MISMATCH);
        requireQuantity(plan, input.expectedQuantity());
        return new Terms(input.clientOrderId(), plan.tradingDay(), input.kind(), plan.symbol(), Side.SELL,
                plan.heldQuantity(), input.limitPrice(), null, input.venue(), null);
    }

    private static void requireQuantity(Plan plan, long expected) {
        if (plan.step() != Step.REVIEW_SELL || plan.heldQuantity() != expected || expected <= 0)
            throw new OrderBlock(Reason.ORDER_STATE_CHANGED);
    }

    void mark(long user, long account, UUID id) {
        if (db.update("""
                UPDATE live_orders SET sell_all=true WHERE user_id=? AND account_id=? AND id=?
                    AND state='DRAFT' AND side='SELL' AND action_kind IN ('LIMIT','MARKET')
                """,user,account,id) != 1) throw new OrderBlock(Reason.ORDER_STATE_CHANGED);
    }

    boolean recheck(long user, long account, UUID id, Terms terms) {
        if (terms.side() != Side.SELL || terms.kind() != Kind.LIMIT && terms.kind() != Kind.MARKET) return false;
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT sell_all FROM live_orders WHERE user_id=? AND account_id=? AND id=?
                """, Boolean.class, user, account, id))) return false;
        if (!terms.tradingDay().equals(LocalDate.now(clock))) throw new OrderBlock(Reason.DRAFT_EXPIRED);
        requireQuantity(read(user, account, terms.symbol()), terms.quantity());
        return true;
    }
}
