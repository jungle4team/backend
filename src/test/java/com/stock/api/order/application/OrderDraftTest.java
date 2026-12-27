package com.stock.api.order.application;

import com.stock.api.order.application.OrderDraft.Terms;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import com.stock.api.order.port.VirtualBalanceReader.Position;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class OrderDraftTest {
    final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    final Terms terms = new Terms(UUID.randomUUID(), "005930", Side.BUY, 100, 2);
    final OrderDraft draft = OrderDraft.create(1, account, terms, DAY, OPEN);

    @Test void requiresExplicitApprovalOfUnchangedOrderForSameOwnerAndDay() {
        assertEquals(draft.order(), draft.confirm(1, account, terms, true, DAY, OPEN.plusSeconds(299)));
        assertThrows(SecurityException.class, () -> draft.confirm(2, account, terms, true, DAY, OPEN));
        assertThrows(SecurityException.class, () -> draft.confirm(1, new VirtualAccount(UUID.randomUUID()),
                terms, true, DAY, OPEN));
        assertThrows(IllegalStateException.class, () -> draft.confirm(1, account, terms, false, DAY, OPEN));
        var changed = new Terms(terms.clientOrderId(), "005930", Side.BUY, 99, 2);
        assertThrows(IllegalStateException.class, () -> draft.confirm(1, account, changed, true, DAY, OPEN));
        assertThrows(IllegalStateException.class, () -> draft.confirm(1, account, terms, true, DAY.plusDays(1), OPEN));
    }

    @Test void marksHoldingsAtLimitIncludingReservationsAndRoundsOnce() {
        var balance = new Balance(account, 500, 100, Map.of("005930", new Position(4, 1, BigDecimal.TEN)));
        assertEquals(200, draft.expectedAmount());
        assertEquals(new BigDecimal("66.67"), draft.preview(balance).projectedWeightPercent());
        var sell = OrderDraft.create(1, account, new Terms(UUID.randomUUID(), "005930", Side.SELL, 100, 2), DAY, OPEN);
        assertEquals(new BigDecimal("22.22"), sell.preview(balance).projectedWeightPercent());
        assertEquals(200, sell.expectedAmount());
        assertNull(sell.preview(new Balance(account, 500, 0, Map.of())).projectedWeightPercent());
    }

    @Test void unknownMarksImpossiblePositionAndWrongAccountFailClosed() {
        var other = new Balance(account, 500, 0, Map.of("000660", new Position(1, 0, BigDecimal.ONE)));
        assertNull(draft.preview(other).projectedWeightPercent());
        assertNull(draft.preview(new Balance(account, 0, 0, Map.of())).projectedWeightPercent());
        assertNull(draft.preview(new Balance(account, 199, 0, Map.of())).projectedWeightPercent());
        assertThrows(SecurityException.class, () -> draft.preview(
                new Balance(new VirtualAccount(UUID.randomUUID()), 500, 0, Map.of())));
        var large = new Balance(account, Long.MAX_VALUE, 0,
                Map.of("005930", new Position(Long.MAX_VALUE, 0, BigDecimal.ONE)));
        assertEquals(new BigDecimal("99.01"), draft.preview(large).projectedWeightPercent());
    }

    @Test void reservationsLimitTheOrderButRemainInTheDenominator() {
        assertNull(draft.preview(new Balance(account, 300, 101, Map.of())).projectedWeightPercent());
        assertEquals(new BigDecimal("66.67"),
                draft.preview(new Balance(account, 300, 100, Map.of())).projectedWeightPercent());
        var sell = OrderDraft.create(1, account, new Terms(UUID.randomUUID(), "005930", Side.SELL, 100, 2), DAY, OPEN);
        assertNull(sell.preview(new Balance(account, 0, 0,
                Map.of("005930", new Position(2, 1, BigDecimal.ONE)))).projectedWeightPercent());
        assertEquals(new BigDecimal("0.00"), sell.preview(new Balance(account, 0, 0,
                Map.of("005930", new Position(2, 0, BigDecimal.ONE)))).projectedWeightPercent());
        assertEquals(new BigDecimal("100.00"), draft.preview(new Balance(account, 200, 0,
                Map.of("000660", new Position(0, 0, BigDecimal.ZERO)))).projectedWeightPercent());
    }

    @Test void expiresAtFiveMinutesEvenWhenMarketClockIsPaused() {
        assertThrows(IllegalStateException.class, () ->
                draft.confirm(1, account, terms, true, DAY, OPEN.plusSeconds(300)));
        assertThrows(ArithmeticException.class, () -> OrderDraft.create(1, account,
                new Terms(terms.clientOrderId(), "005930", Side.BUY, Long.MAX_VALUE, 2), DAY, OPEN));
    }
}
