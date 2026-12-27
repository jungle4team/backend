package com.stock.api.order.application;

import com.stock.api.order.application.OrderJournal.Entry;
import com.stock.api.order.application.VirtualOrderService.*;
import com.stock.api.order.mock.InMemoryMockOrders;
import com.stock.api.order.port.OrderGateway;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.io.IOException;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VirtualOrderServiceTest {
    private final Access access = mock(Access.class);
    private final Owner owner = new Owner(1, new VirtualAccount(UUID.randomUUID()));
    private final Clock clock = Clock.fixed(OPEN, KST);
    private final InMemoryMockOrders mock = new InMemoryMockOrders(clock, Duration.ofSeconds(5));
    private final OrderGateway gateway = spy(mock);
    private final OrderJournal journal = mock(OrderJournal.class);
    private final VirtualOrderService service = new VirtualOrderService(access, clock, clock, journal, gateway, mock);
    private final OrderDraft.Terms terms = new OrderDraft.Terms(UUID.randomUUID(), "005930", Side.BUY, 100, 3);
    private Entry current;
    private UUID id;

    @BeforeEach void setup() {
        when(access.requireOwner()).thenReturn(owner);
        mock.seed(new Balance(owner.account(), 300, 0, Map.of()));
        when(journal.create(any())).thenAnswer(i -> current = new Entry(i.getArgument(0), State.DRAFT, null, false));
        id = service.draft(terms).draft().id();
        when(journal.get(id)).thenAnswer(i -> current);
        when(journal.claim(eq(id), any())).thenReturn(true);
        when(journal.record(eq(id), any())).thenAnswer(i -> {
            Receipt r = i.getArgument(1);
            return current = new Entry(current.draft(), r.state(), r, false);
        });
        doAnswer(i -> current = new Entry(current.draft(), State.UNKNOWN, null, false)).when(journal).unknown(id);
        when(journal.beginCancel(id)).thenAnswer(i -> {
            current = new Entry(current.draft(), current.state(), current.receipt(), true);
            return true;
        });
    }

    @Test void submitAndCancelAtMostOnceAndCheckOwnershipOnEveryRead() {
        assertEquals(State.OPEN, service.submit(id, terms, true).state());
        assertEquals(State.OPEN, service.submit(id, terms, true).state());
        assertEquals(State.CANCELED, service.cancel(id).state());
        assertEquals(State.CANCELED, service.cancel(id).state());
        verify(gateway).submit(any());
        verify(gateway).cancel(any());
        when(access.requireOwner()).thenReturn(new Owner(2, owner.account()));
        assertThrows(SecurityException.class, () -> service.find(id));
    }

    @Test void lostReceiptDoesNotRetryEvenAfterEmptyLookup() {
        doThrow(new OutcomeUnknown(new IOException())).when(gateway).submit(any());
        assertEquals(State.UNKNOWN, service.submit(id, terms, true).state());
        assertEquals(State.UNKNOWN, service.find(id).state());
        assertEquals(State.UNKNOWN, service.submit(id, terms, true).state());
        var receipt = mock.submit(current.draft().order());
        doReturn(Optional.of(receipt)).when(gateway).find(any());
        assertEquals(State.OPEN, service.find(id).state());
        verify(gateway).submit(any());
    }

    @Test void lostCancellationKeepsLastReceiptUntilReconciled() {
        var accepted = service.submit(id, terms, true);
        doThrow(new OutcomeUnknown(new IOException())).when(gateway).cancel(any());
        assertTrue(service.cancel(id).cancelPending());
        assertEquals(accepted.receipt(), service.cancel(id).receipt());
        verify(gateway).cancel(any());
        assertEquals(0, mock.balance(owner.account()).availableCash());
    }

    @Test void marketGateOrMissingConfirmationPreventsSubmission() {
        assertThrows(IllegalStateException.class, () -> service.submit(id, terms, false));
        doThrow(new IllegalStateException()).when(access).requireTradable(any(), any());
        assertThrows(IllegalStateException.class, () -> service.submit(id, terms, true));
        verify(journal, never()).claim(any(), any());
        verify(gateway, never()).submit(any());
    }
}
