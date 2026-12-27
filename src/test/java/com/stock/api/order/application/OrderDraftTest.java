package com.stock.api.order.application;

import com.stock.api.order.application.OrderDraft.Terms;
import com.stock.api.order.port.OrderGateway.*;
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

    @Test void expiresAtFiveMinutesEvenWhenMarketClockIsPaused() {
        assertThrows(IllegalStateException.class, () ->
                draft.confirm(1, account, terms, true, DAY, OPEN.plusSeconds(300)));
        assertThrows(ArithmeticException.class, () -> OrderDraft.create(1, account,
                new Terms(terms.clientOrderId(), "005930", Side.BUY, Long.MAX_VALUE, 2), DAY, OPEN));
    }
}
