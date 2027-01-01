package com.stock.api.order.execution;

import com.stock.api.kis.KisOrderHistory;
import com.stock.api.kis.KisTradeProfit;
import com.stock.api.order.port.OrderGateway.Side;
import com.stock.api.order.port.OrderGateway.State;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Compare read-only snapshots. Never distribute a total across multiple orders on the same side. */
public final class OrderSettlement {
    private OrderSettlement() {}

    public enum Status { PENDING, NO_FILL, OUT_OF_RANGE, AMBIGUOUS, MISMATCH, PARTIAL, MATCHED }
    public enum ProfitStatus { UNAVAILABLE, INCOMPLETE, BASIS_UNCONFIRMED, MATCHED_NET, MATCHED_GROSS, MATCHED_BOTH, MISMATCH }

    public record Leg(UUID orderId, long filledAmountKrw, Long feeKrw, Long taxKrw, Long cashAmountKrw) {}
    public record RoundTrip(Leg buy, Leg sell, long grossProfitKrw, Long netProfitKrw,
                            Long brokerRealizedProfitKrw, Long differenceFromNetKrw, ProfitStatus profitStatus) {}

    public record ZeroCostReview(LocalDate checkedOn, LocalDate settlementDay, boolean pending) {}

    public enum Timing { UNVERIFIED, PROVISIONAL, RECHECKED }
    public enum PendingReason {
        FILL_UNCONFIRMED("원장의 체결 수량과 주문 식별 정보를 확인하고 있어요."),
        DAILY_HISTORY("한투 일별 체결 내역에 주문이 모두 반영되지 않았어요."),
        PROFIT_HISTORY("체결금액은 확인됐고 한투 매매손익 내역을 기다리고 있어요."),
        COSTS_MISSING("한투가 수수료와 세금을 아직 제공하지 않았어요."),
        ZERO_COST_REVIEW("한투가 수수료 또는 매도 세금을 0원으로 응답했어요. 결제일이 지난 뒤 다시 대조해요."),
        CALENDAR_UNAVAILABLE("결제일을 확인할 수 없어 잠정 금액을 표시해요.");
        public final String message;
        PendingReason(String message) { this.message = message; }
    }
    /** Separate from the legacy matched fields so older clients never book provisional zero costs. */
    public record Observed(Leg order, RoundTrip roundTrip) {}

    public record SettlementReport(UUID orderId, LocalDate tradingDay, String symbol, Side side, Status status,
                         Long filledAmountKrw,
                         Long matchedFeeKrw, Long matchedTaxKrw, Long cashAmountKrw,
                         RoundTrip roundTrip, ZeroCostReview zeroCostReview,
                         Timing timing, LocalDate checkedOn, LocalDate settlementDay, PendingReason pendingReason,
                         String pendingMessage, Observed observed) {}

    public record Ledger(UUID id, LocalDate day, String symbol, Side side, State state, boolean cancel,
                         String branch, String number, String original, long quantity, Long filled, BigDecimal noticeAmount,
                         String venue, BigDecimal confirmedAmount) {
        @Override public String toString() { return "Ledger[" + state + "]"; }

        private SettlementReport pending(Status reason) {
            return new SettlementReport(id, day, symbol, side, reason,
                    null, null, null, null, null, null,
                    Timing.UNVERIFIED, null, null, null, null, null);
        }

        private SettlementReport waiting(LocalDate today, PendingReason reason, Long amount) {
            return new SettlementReport(id, day, symbol, side, Status.PENDING,
                    amount, null, null, null, null, null,
                    Timing.UNVERIFIED, today, null, reason, reason.message, null);
        }

        private boolean identifiedFill() {
            return (state == State.FILLED || state == State.CANCELED) && filled != null && filled > 0
                    && branch != null && number != null;
        }

        private boolean complementary(Ledger other) {
            return !id.equals(other.id) && !other.cancel && other.identifiedFill()
                    && day.equals(other.day) && symbol.equals(other.symbol) && side != other.side
                    && state == State.FILLED && other.state == State.FILLED && filled.equals(other.filled)
                    && original == null && other.original == null && !number.equals(other.number);
        }

        private boolean matches(KisOrderHistory.Entry trade) {
            return trade.venue() != null && venue.equals(trade.venue().name())
                    && (confirmedAmount == null || confirmedAmount.compareTo(trade.filledAmountKrw()) == 0)
                    && number.equals(trade.orderNo()) && branch.equals(trade.branch())
                    && Objects.equals(original, trade.originalOrderNo()) && side.name().equals(trade.side().name())
                    && trade.quantity() == quantity && trade.filledQuantity() == filled && trade.remainingQuantity() == 0
                    && trade.rejectedQuantity() == 0 && trade.cancelledQuantity() == quantity - filled
                    && (noticeAmount == null || noticeAmount.compareTo(trade.filledAmountKrw()) == 0)
                    && (state == State.FILLED ? trade.status() == KisOrderHistory.Status.FILLED
                                              : trade.status() == KisOrderHistory.Status.CANCELLED);
        }

        public SettlementReport compare(LocalDate today, List<Ledger> others, Supplier<KisOrderHistory> history,
                                        Supplier<KisTradeProfit> profit, Supplier<LocalDate> settlementDay) {
            if (cancel || state == State.REJECTED || (state == State.CANCELED && filled != null && filled == 0))
                return pending(Status.NO_FILL);
            if (!identifiedFill()) return waiting(today, PendingReason.FILL_UNCONFIRMED, null);
            if (others.size() > 1 || (!others.isEmpty() && !complementary(others.getFirst())))
                return pending(Status.AMBIGUOUS);
            if (day.isAfter(today) || !day.isAfter(today.minusMonths(3))) return pending(Status.OUT_OF_RANGE);
            var daily = history.get();
            if (!day.equals(daily.date())) return pending(Status.MISMATCH);
            var trades = daily.orders().stream().filter(e -> symbol.equals(e.symbol()))
                    .filter(e -> e.filledQuantity() > 0 || e.filledAmountKrw().signum() != 0).toList();
            if (trades.size() < 1 + others.size()) return waiting(today, PendingReason.DAILY_HISTORY, null);
            if (trades.size() > 1 + others.size()) return pending(Status.AMBIGUOUS);
            var trade = trades.stream().filter(this::matches).findFirst().orElse(null);
            if (trade == null) return pending(Status.MISMATCH);
            Ledger other = others.isEmpty() ? null : others.getFirst();
            var opposite = other == null ? null : trades.stream().filter(other::matches).findFirst().orElse(null);
            if (other != null && opposite == null) return pending(Status.MISMATCH);
            long principal;
            try {
                principal = trade.filledAmountKrw().longValueExact();
                if (principal <= 0) return pending(Status.MISMATCH);
            } catch (ArithmeticException invalid) {
                return pending(Status.MISMATCH);
            }
            var summary = profit.get();
            if (!day.equals(summary.day()) || !symbol.equals(summary.symbol())) return pending(Status.MISMATCH);
            if (summary.rows().isEmpty()) return waiting(today, PendingReason.PROFIT_HISTORY, principal);
            if (summary.rows().size() != 1) return pending(Status.AMBIGUOUS);
            var row = summary.rows().getFirst();
            if (row.loan() || !"현금".equals(row.tradeType())) return pending(Status.AMBIGUOUS);
            boolean buy = side == Side.BUY;
            if (!matchesAmount(trade, row)) return pending(Status.MISMATCH);
            try {
                if (other == null) {
                    if ((buy ? row.sellQuantity() : row.buyQuantity()) > 0) return pending(Status.AMBIGUOUS);
                    if (row.feeKrw() == null && row.taxKrw() == null) return waiting(today, PendingReason.COSTS_MISSING, principal);
                    var totals = summary.totals();
                    Long reportedCash = totals == null ? null : (buy ? totals.buy() : totals.sell()).cashAmountKrw();
                    var costs = new KisTradeProfit.SideCosts(row.feeKrw(), row.taxKrw(), reportedCash);
                    var single = leg(buy ? row.buyAmountKrw() : row.sellAmountKrw(), costs);
                    return report(single, single.cashAmountKrw() == null ? Status.PARTIAL : Status.MATCHED, null, today, settlementDay, zero(costs, side));
                }
                if (!matchesAmount(opposite, row)) return pending(Status.MISMATCH);
                if (summary.totals() == null) return pending(Status.AMBIGUOUS);
                boolean zeroCost = zero(summary.totals().buy(), Side.BUY) || zero(summary.totals().sell(), Side.SELL);
                var purchase = (buy ? this : other).leg(row.buyAmountKrw(), summary.totals().buy());
                var sale = (buy ? other : this).leg(row.sellAmountKrw(), summary.totals().sell());
                var boughtAt = (buy ? trade : opposite).orderedAt();
                var soldAt = (buy ? opposite : trade).orderedAt();
                boolean basis = Long.valueOf(0).equals(row.holdingQuantity()) && boughtAt != null &&
                        soldAt != null && !soldAt.isBefore(boughtAt);
                var pair = reconcile(purchase, sale, row.realizedProfitKrw() != null
                        ? row.realizedProfitKrw() : summary.totals().realizedProfitKrw(), basis);
                var status = switch (pair.profitStatus()) {
                    case MATCHED_NET, MATCHED_GROSS, MATCHED_BOTH -> Status.MATCHED;
                    case MISMATCH -> Status.MISMATCH;
                    default -> Status.PARTIAL;
                };
                return report(buy ? purchase : sale, status, pair, today, settlementDay, zeroCost);
            } catch (ArithmeticException invalid) {
                return pending(Status.MISMATCH);
            }
        }

        private static boolean zero(KisTradeProfit.SideCosts costs, Side side) {
            return Long.valueOf(0).equals(costs.feeKrw()) ||
                    (side == Side.SELL && Long.valueOf(0).equals(costs.taxKrw()));
        }

        private boolean matchesAmount(KisOrderHistory.Entry trade, KisTradeProfit.Row row) {
            boolean buy = trade.side() == KisOrderHistory.Side.BUY;
            long amount = buy ? row.buyAmountKrw() : row.sellAmountKrw();
            return amount > 0 && (buy ? row.buyQuantity() : row.sellQuantity()) == trade.filledQuantity()
                    && trade.filledAmountKrw().compareTo(BigDecimal.valueOf(amount)) == 0;
        }

        private Leg leg(long amount, KisTradeProfit.SideCosts costs) {
            Long cash = null;
            if (costs.feeKrw() != null && costs.taxKrw() != null) {
                long charges = Math.addExact(costs.feeKrw(), costs.taxKrw());
                cash = side == Side.BUY ? Math.addExact(amount, charges) : Math.subtractExact(amount, charges);
            }
            if (cash != null && (cash < 0 || costs.cashAmountKrw() != null && !cash.equals(costs.cashAmountKrw())))
                throw new ArithmeticException("Conflicting settlement amount");
            return new Leg(id, amount, costs.feeKrw(), costs.taxKrw(), cash);
        }

        private SettlementReport report(Leg leg, Status status, RoundTrip pair, LocalDate today,
                                        Supplier<LocalDate> calendar, boolean zeroCost) {
            // A calendar alone cannot confirm a cost. Each comparison already read both broker responses.
            boolean due = today.isAfter(day.plusDays(2));
            LocalDate date = due ? calendar.get() : null;
            if (date != null && date.isBefore(day.plusDays(2))) date = null;
            boolean elapsed = date != null && today.isAfter(date);
            var review = zeroCost ? new ZeroCostReview(today, date, !elapsed) : null;
            var observed = new Observed(leg, pair);
            if (zeroCost && !elapsed) {
                var reason = due && date == null ? PendingReason.CALENDAR_UNAVAILABLE : PendingReason.ZERO_COST_REVIEW;
                return new SettlementReport(id, day, symbol, side, Status.PENDING,
                        leg.filledAmountKrw(), null, null, null, null, review,
                        Timing.PROVISIONAL, today, date, reason, reason.message, observed);
            }
            var timing = status != Status.MATCHED ? Timing.UNVERIFIED
                    : elapsed ? Timing.RECHECKED : Timing.PROVISIONAL;
            return new SettlementReport(id, day, symbol, side, status,
                    leg.filledAmountKrw(), leg.feeKrw(), leg.taxKrw(), leg.cashAmountKrw(),
                    pair, review,
                    timing, today, date, null, null, observed);
        }
    }

    private static RoundTrip reconcile(Leg buy, Leg sell, Long reported, boolean basis) {
        long gross = Math.subtractExact(sell.filledAmountKrw(), buy.filledAmountKrw());
        Long net = buy.cashAmountKrw() == null || sell.cashAmountKrw() == null ? null
                : Math.subtractExact(sell.cashAmountKrw(), buy.cashAmountKrw());
        Long delta = reported == null || net == null ? null : Math.subtractExact(reported, net);
        ProfitStatus status;
        if (net == null) status = ProfitStatus.INCOMPLETE;
        else if (reported == null) status = ProfitStatus.UNAVAILABLE;
        else if (!basis) status = ProfitStatus.BASIS_UNCONFIRMED;
        else if (reported.equals(net)) status = reported == gross ? ProfitStatus.MATCHED_BOTH : ProfitStatus.MATCHED_NET;
        else status = reported == gross ? ProfitStatus.MATCHED_GROSS : ProfitStatus.MISMATCH;
        return new RoundTrip(buy, sell, gross, net, reported, delta, status);
    }
}
