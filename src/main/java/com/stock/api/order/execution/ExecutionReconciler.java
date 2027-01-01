package com.stock.api.order.execution;

import com.stock.api.order.execution.KisExecutions.Event;
import com.stock.api.order.execution.KisExecutions.Notice;
import com.stock.api.order.execution.KisExecutions.Order;
import com.stock.api.order.execution.KisExecutions.Snapshot;

import java.time.LocalTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** One instance per broker order number. Discard with the trading session. */
public final class ExecutionReconciler {
    public enum Change { FIRST, ADVANCED, DUPLICATE, OUT_OF_ORDER, STALE, CONFLICT }
    public enum Coverage { AWAITING_DAILY, UNRESOLVED, NOTICE_AHEAD, POSSIBLE_MISSING_NOTICE, MATCHED, CONFLICT }

    public record Result(Change change, Coverage coverage, Optional<Snapshot> confirmed) {
        boolean current() {
            return confirmed.isPresent() && (change == Change.FIRST || change == Change.ADVANCED || change == Change.DUPLICATE);
        }

        boolean complete() {
            return current() && (coverage == Coverage.MATCHED || coverage == Coverage.POSSIBLE_MISSING_NOTICE);
        }
    }

    private final Order order;
    private final Set<Notice> seen = new LinkedHashSet<>();
    private LocalTime latest;
    private long observed;
    private boolean rejected;
    private boolean unresolved;
    private boolean inconsistent;
    private Snapshot confirmed;

    public ExecutionReconciler(Order order) {
        this.order = java.util.Objects.requireNonNull(order);
    }

    record History(Order order, Snapshot confirmed, List<Notice> notices) {}

    synchronized History history() {
        return new History(order, confirmed, List.copyOf(seen));
    }

    static ExecutionReconciler restore(History history) {
        var book = new ExecutionReconciler(history.order());
        // A later notice may contradict the last accepted lookup. Preserve both on recovery.
        if (history.confirmed() != null) book.accept(history.confirmed());
        history.notices().forEach(book::accept);
        return book;
    }

    public synchronized Result accept(Notice notice) {
        checkOrder(notice.order());
        if (!seen.add(notice)) return result(Change.DUPLICATE);
        Change change = latest == null ? Change.FIRST
                : notice.time().isBefore(latest) ? Change.OUT_OF_ORDER : Change.ADVANCED;
        if (change != Change.OUT_OF_ORDER) latest = notice.time();
        // Identical fills in the same second cannot be distinguished from retransmissions.
        if (notice.event() == Event.FILL) {
            if (notice.quantity() > order.quantity() - observed) inconsistent = true;
            else observed += notice.quantity();
        }
        rejected |= notice.event() == Event.REJECTED;
        unresolved |= notice.event() == Event.UNKNOWN || notice.event() == Event.CONFIRMED;
        return result(change);
    }

    public synchronized Result accept(Snapshot next) {
        checkOrder(next.order());
        if (confirmed != null) {
            // Optional totals can be absent on old rows or on a later inquiry.
            if (next.filled() == confirmed.filled() && next.remaining() == confirmed.remaining()
                    && next.canceled() == confirmed.canceled() && next.rejected() == confirmed.rejected()
                    && next.exchange().equals(confirmed.exchange())) {
                if (confirmed.filledAmountKrw() != null && next.filledAmountKrw() != null
                        && !confirmed.filledAmountKrw().equals(next.filledAmountKrw())) return result(Change.CONFLICT);
                return result(Change.DUPLICATE);
            }
            if (dominates(confirmed, next)) return result(Change.STALE);
            if (confirmed.remaining() == 0 || !dominates(next, confirmed)
                    || (confirmed.state() != next.state() && !confirmed.state().canTransitionTo(next.state()))) {
                return result(Change.CONFLICT);
            }
        }
        if (contradictsNotices(next)) return result(Change.CONFLICT);
        Change change = confirmed == null ? Change.FIRST : Change.ADVANCED;
        confirmed = next;
        return result(change);
    }

    // A delayed lookup can catch up only within its still executable quantity.
    private boolean contradictsNotices(Snapshot snapshot) {
        return inconsistent || observed > snapshot.filled() + snapshot.remaining()
                || (rejected && snapshot.rejected() == 0);
    }

    private static boolean dominates(Snapshot a, Snapshot b) {
        return a.filled() >= b.filled() && a.remaining() <= b.remaining()
                && a.canceled() >= b.canceled() && a.rejected() >= b.rejected();
    }

    private void checkOrder(Order candidate) {
        if (!order.equals(candidate)) throw new IllegalArgumentException("Different broker order");
    }

    private Result result(Change change) {
        Coverage status = change == Change.CONFLICT ? Coverage.CONFLICT : coverage();
        return new Result(change, status, Optional.ofNullable(confirmed));
    }

    private Coverage coverage() {
        if (inconsistent || rejected && observed > 0) return Coverage.CONFLICT;
        if (confirmed == null) return Coverage.AWAITING_DAILY;
        if (contradictsNotices(confirmed)) return Coverage.CONFLICT;
        if (observed > confirmed.filled()) return Coverage.NOTICE_AHEAD;
        if (unresolved) return Coverage.UNRESOLVED;
        if (seen.isEmpty() || observed < confirmed.filled() || !rejected && confirmed.rejected() > 0
                || confirmed.canceled() > 0) return Coverage.POSSIBLE_MISSING_NOTICE;
        return Coverage.MATCHED;
    }
}
