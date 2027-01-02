package com.stock.api.order.execution;

import com.stock.api.kis.KisOrderHistory;
import com.stock.api.kis.KisTradeProfit;
import com.stock.api.order.execution.OrderSettlement.Ledger;
import com.stock.api.order.port.OrderGateway.Side;
import com.stock.api.order.port.OrderGateway.State;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static com.stock.api.order.execution.OrderSettlement.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class OrderSettlementTest {
    private final LocalDate date = LocalDate.of(2026, 12, 24);
    private Ledger buy(long filled) {
        return new Ledger(UUID.randomUUID(), date,"005930", Side.BUY,
                filled == 5 ? State.FILLED : State.CANCELED,false,"00012","0000000007",
                null,5,filled,null,"KRX",null);
    }

    private OrderSettlement.SettlementReport match(long filled, Long fee) {
        return matchAsOf(filled, fee, date, () -> fail());
    }

    private OrderSettlement.SettlementReport matchAsOf(long filled, Long fee, LocalDate today,
                                                       java.util.function.Supplier<LocalDate> calendar) {
        var entry = new KisOrderHistory.Entry("0000000007",null,KisOrderHistory.OrderRole.ORIGINAL,
                null,"005930",KisOrderHistory.OrderVenue.KRX,null,KisOrderHistory.Side.BUY,null,
                filled == 5 ? KisOrderHistory.Status.FILLED : KisOrderHistory.Status.CANCELLED,
                BigDecimal.valueOf(70000),5,filled,0,5-filled,0,
                BigDecimal.valueOf(filled*70000),BigDecimal.ZERO,"00012","00",null,null,false);
        var totals = new KisTradeProfit.Row("현금",filled,filled*70000,0,0,fee,0L,false);
        return buy(filled).compare(today, List.of(), () -> new KisOrderHistory(date,null,List.of(entry)),
                () -> new KisTradeProfit(date,"005930", List.of(totals)), calendar);
    }

    @Test void buyCostIsAddedOnceEvenForPartialCancellation() {
        assertEquals(350035L, match(5,35L).cashAmountKrw());
        var partial = match(2,12L);
        assertEquals(MATCHED, partial.status());
        assertEquals(140012L, partial.cashAmountKrw());
        assertEquals(MISMATCH, match(5,Long.MAX_VALUE).status());
    }

    private OrderSettlement.SettlementReport pair(LocalDate today, Long fee, LocalDate settlement) {
        var buy = new Ledger(UUID.randomUUID(), date, "010140", Side.BUY, State.FILLED, false, "00123",
                "0000000011", null, 1, 1L, null, "NXT", null);
        var sell = new Ledger(UUID.randomUUID(), date, "010140", Side.SELL, State.FILLED, false, "00123",
                "0000000012", null, 1, 1L, null, "NXT", null);
        var legs = List.of(buy, sell).stream().map(l -> {
            boolean sale = l == sell;
            var price = BigDecimal.valueOf(sale ? 15180 : 15190);
            return new KisOrderHistory.Entry(l.number(), null, KisOrderHistory.OrderRole.ORIGINAL,
                    date.atTime(19, sale ? 29 : 14).atOffset(java.time.ZoneOffset.ofHours(9)),
                    "010140", KisOrderHistory.OrderVenue.NXT, null, KisOrderHistory.Side.valueOf(l.side().name()), null, KisOrderHistory.Status.FILLED,
                    price, 1, 1, 0, 0, 0, price, BigDecimal.ZERO, l.branch(), "00", null, null, false);
        }).toList();
        long net = -39 - (fee == null ? 0 : fee);
        var row = new KisTradeProfit.Row("현금",1,15190,1,15180,fee,29L,false,net,0L);
        var totals = new KisTradeProfit.Totals(new KisTradeProfit.SideCosts(0L,0L,15190L),
                new KisTradeProfit.SideCosts(fee,29L,fee == null ? null : 15151L-fee), net);
        return sell.compare(today,List.of(buy),() -> new KisOrderHistory(date,null,legs),
                () -> new KisTradeProfit(date,"010140",List.of(row),totals), () -> settlement);
    }

    @Test void provisionalAmountsAreVisibleButOnlyFreshPostSettlementDataCanBeRechecked() {
        var settlement = date.plusDays(4);
        var before = pair(date,0L,settlement);
        assertEquals(PENDING,before.status());
        assertEquals(15180L,before.filledAmountKrw());
        assertNull(before.matchedFeeKrw());
        assertNull(before.roundTrip());
        var observed = before.observed().roundTrip();
        assertEquals(0L,observed.sell().feeKrw());
        assertEquals(29L,observed.sell().taxKrw());
        assertEquals(15151L,observed.sell().cashAmountKrw());
        assertEquals(-10L,observed.grossProfitKrw());
        assertEquals(-39L,observed.netProfitKrw());
        assertEquals(-39L,observed.brokerRealizedProfitKrw());
        assertNull(pair(date,null,settlement).observed().roundTrip().netProfitKrw());
        assertEquals(PENDING,pair(settlement,0L,settlement).status());
        var after = pair(settlement.plusDays(1),0L,settlement);
        assertEquals(MATCHED,after.status());
        assertEquals(OrderSettlement.Timing.RECHECKED,after.timing());
        assertEquals(-39L,after.roundTrip().netProfitKrw());
        assertEquals(-42L,pair(settlement.plusDays(1),3L,settlement).roundTrip().netProfitKrw());
        assertEquals(PARTIAL,pair(settlement.plusDays(1),null,settlement).status());
    }

    @Test void noBrokerCallsWhenOrderCannotBeAttributed() {
        assertEquals(NO_FILL, buy(0).compare(date, List.of(), () -> fail(), () -> fail(), () -> fail()).status());
        assertEquals(AMBIGUOUS, buy(5).compare(date, List.of(buy(5)), () -> fail(), () -> fail(), () -> fail()).status());
        assertEquals(OUT_OF_RANGE, buy(5).compare(date.plusMonths(3), List.of(), () -> fail(), () -> fail(), () -> fail()).status());
    }

    @Test void settleOnlyAfterSecondSettlementDayAndOnlyUsingFreshReads() {
        LocalDate settlement = date.plusDays(5);
        var before = matchAsOf(5,0L, date.plusDays(2), () -> fail());
        assertEquals(PENDING,before.status());
        assertNull(before.matchedFeeKrw());
        assertEquals(OrderSettlement.PendingReason.ZERO_COST_REVIEW, before.pendingReason());
        assertEquals(OrderSettlement.Timing.PROVISIONAL, before.timing());
        assertEquals(0L, before.observed().order().feeKrw());
        assertEquals(350000L, before.observed().order().cashAmountKrw());
        assertEquals(OrderSettlement.PendingReason.CALENDAR_UNAVAILABLE,
                matchAsOf(5,0L,settlement.plusDays(1), () -> null).pendingReason());
        assertEquals(PENDING, matchAsOf(5,0L,settlement.minusDays(1), () -> settlement).status());
        assertEquals(PENDING, matchAsOf(5,0L,settlement, () -> settlement).status());
        assertEquals(PENDING, matchAsOf(5,0L,settlement.plusDays(1), () -> null).status());
        var after = matchAsOf(5,0L,settlement.plusDays(1), () -> settlement);
        assertEquals(MATCHED, after.status());
        assertFalse(after.zeroCostReview().pending());
        assertEquals(OrderSettlement.Timing.RECHECKED, after.timing());
        assertNull(after.pendingReason());
        assertEquals(0L, after.matchedFeeKrw());
        assertEquals(350000L, after.cashAmountKrw());
        assertEquals(350017L, matchAsOf(5,17L,settlement.plusDays(1), () -> settlement).cashAmountKrw());
    }
}
