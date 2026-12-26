package com.stock.api.order.port;

import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.*;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static com.stock.api.market.stream.MarketFixture.DAY;
import static com.stock.api.market.stream.MarketFixture.OPEN;
import static org.junit.jupiter.api.Assertions.*;

class OrderContractTest {
    private final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    private final Key key = new Key(account, UUID.randomUUID());
    private final LimitOrder buy = new LimitOrder(key, "005930", DAY, Side.BUY, 100, 10);
    private final Execution first = new Execution("a", new Fill(99, 4, OPEN.plusSeconds(1)));
    private final Execution second = new Execution("b", new Fill(100, 6, OPEN.plusSeconds(2)));

    private Receipt receipt(State state, Execution... executions) {
        return new Receipt(buy, OPEN, state, List.of(executions), Optional.empty());
    }

    @Test void unknownIsLocalAndOnlyReconcilesToAConfirmedSnapshot() {
        assertTrue(State.DRAFT.canTransitionTo(State.SUBMITTING));
        assertFalse(State.DRAFT.canTransitionTo(State.FILLED));
        assertTrue(State.SUBMITTING.canTransitionTo(State.UNKNOWN));
        for (var state : State.values()) {
            assertEquals(state.confirmed(), State.UNKNOWN.canTransitionTo(state));
            if (!state.confirmed()) assertThrows(IllegalArgumentException.class, () -> receipt(state));
        }
    }

    @Test void cumulativeHistorySurvivesPartialFillAndCancellation() {
        var open = receipt(State.OPEN);
        var partial = receipt(State.PARTIALLY_FILLED, first);
        assertTrue(partial.advances(open));
        assertEquals(4, partial.filledQuantity());
        assertEquals(6, partial.remainingQuantity());
        var canceled = receipt(State.CANCELED, first);
        assertTrue(canceled.advances(partial));
        assertEquals(4, canceled.filledQuantity());
        assertEquals(0, canceled.remainingQuantity());
        assertFalse(partial.advances(canceled));
        assertFalse(open.advances(partial));
        assertFalse(partial.advances(partial));
        var filled = receipt(State.FILLED, first, second);
        assertTrue(filled.advances(partial));
        assertTrue(filled.advances(open));
        assertEquals(10, filled.filledQuantity());
        assertEquals(0, filled.remainingQuantity());
        assertFalse(canceled.advances(filled));
        assertFalse(filled.advances(canceled));
    }

    @Test void invalidExecutionsAndConflictingIdsCannotReplaceHistory() {
        assertThrows(IllegalArgumentException.class, () -> receipt(State.PARTIALLY_FILLED, first, first));
        assertThrows(IllegalArgumentException.class, () -> receipt(State.FILLED, first));
        assertThrows(IllegalArgumentException.class, () -> receipt(State.CANCELED, first, second));
        assertThrows(IllegalArgumentException.class, () -> receipt(State.REJECTED));
        assertThrows(IllegalArgumentException.class, () -> receipt(State.FILLED,
                new Execution("bad", new Fill(101, 10, OPEN))));
        assertThrows(IllegalArgumentException.class, () -> receipt(State.FILLED,
                new Execution("old", new Fill(99, 10, OPEN.minusSeconds(1)))));
        var conflict = receipt(State.PARTIALLY_FILLED, new Execution("a", new Fill(98, 4, OPEN)));
        assertThrows(IllegalArgumentException.class, () -> conflict.advances(receipt(State.PARTIALLY_FILLED, first)));
    }

    @Test void cannotReserveMoreThanTotalBalances() {
        assertThrows(IllegalArgumentException.class, () -> new Balance(account, 1, 2, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new Position(2, 3, BigDecimal.ONE));
        assertThrows(IllegalArgumentException.class, () -> new Position(0, 0, BigDecimal.ONE));
    }
}
