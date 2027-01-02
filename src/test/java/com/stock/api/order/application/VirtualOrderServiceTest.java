package com.stock.api.order.application;

import com.stock.api.order.application.OrderJournal.Entry;
import com.stock.api.order.application.OrderJournal.CheckFailure;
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
        doCallRealMethod().when(journal).record(eq(id), any());
        when(journal.record(eq(id), any(), any())).thenAnswer(i -> {
            Receipt r = i.getArgument(1);
            return current = new Entry(current.draft(), r.state(), r, false);
        });
        doAnswer(i -> current = new Entry(current.draft(), State.UNKNOWN, null, false)).when(journal).unknown(id);
        when(journal.beginCancel(id)).thenAnswer(i -> {
            current = new Entry(current.draft(), current.state(), current.receipt(), true);
            return Optional.of(1L);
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

    @Test void notificationFailureDoesNotMaskAnAcceptedOrderOrChangeItsState() {
        var failingListener = new VirtualOrderService(access, clock, clock, journal, gateway, mock,
                receipt -> { throw new IllegalStateException("inbox temporarily offline"); });
        assertEquals(State.OPEN, failingListener.submit(id, terms, true).state());
        assertEquals(State.OPEN, failingListener.submit(id, terms, true).state());
        verify(gateway).submit(any());
        verify(journal, never()).unknown(id);
    }

    @Test void responseLostAfterAcceptanceIsReconciledImmediatelyWithoutResubmission() {
        doAnswer(call -> {
            call.callRealMethod();
            throw new OutcomeUnknown(new IOException());
        }).when(gateway).submit(any());
        assertEquals(State.OPEN, service.submit(id, terms, true).state());
        assertEquals(State.OPEN, service.submit(id, terms, true).state());
        verify(gateway).submit(any());
        verify(gateway).find(current.draft().order().key());
        verify(journal).unknown(id);
    }

    @Test void secondTimeoutLeavesReceiptUnknownAndCannotTriggerASecondSubmission() {
        doThrow(new OutcomeUnknown(new IOException())).when(gateway).submit(any());
        doThrow(new OutcomeUnknown(new IOException())).when(gateway).find(any());
        assertEquals(State.UNKNOWN, service.submit(id, terms, true).state());
        assertEquals(State.UNKNOWN, service.submit(id, terms, true).state());
        verify(gateway).submit(any());
        verify(gateway).find(current.draft().order().key());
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
        verify(journal).cancelUnknown(id, 1L);
        when(journal.recoverableCancel(id)).thenReturn(Optional.of(2L));
        doReturn(Optional.empty(), Optional.of(accepted.receipt())).when(gateway).find(any());
        assertTrue(service.find(id).cancelPending());
        assertEquals(accepted.receipt(), service.cancel(id).receipt());
        verify(journal).record(id, accepted.receipt(), Optional.of(2L));
        assertFalse(current.cancelPending());
        verify(gateway).cancel(any());
        assertEquals(0, mock.balance(owner.account()).availableCash());
    }

    @Test void timeoutAfterCancellationReconcilesWithoutResending() {
        var accepted = service.submit(id, terms, true);
        var key = accepted.draft().order().key();
        doAnswer(call -> {
            call.callRealMethod();
            throw new OutcomeUnknown(new IOException());
        }).when(gateway).cancel(key);
        assertTrue(service.cancel(id).cancelPending());
        when(journal.recoverableCancel(id)).thenReturn(Optional.of(2L));
        assertEquals(State.CANCELED, service.cancel(id).state());
        assertFalse(current.cancelPending());
        verify(gateway).cancel(key);
        assertEquals(300, mock.balance(owner.account()).availableCash());
    }

    @Test void failedMarketCheckAfterAnotherClaimReturnsTheWinningState() {
        doAnswer(i -> {
            current = new Entry(current.draft(), State.SUBMITTING, null, false);
            throw new IllegalStateException("market moved");
        }).when(access).requireTradable(any(), any());
        assertEquals(State.SUBMITTING, service.submit(id, terms, true).state());
        verify(journal).checkFailed(id, CheckFailure.DUPLICATE_CLAIM);
        verify(journal, never()).checkFailed(id, CheckFailure.TRADABILITY);
        verify(journal, never()).claim(any(), any());
        verify(gateway, never()).submit(any());
    }

    @Test void expiredSessionAfterCompetingClaimDoesNotLeakTheWinnerOrLoseTheAudit() {
        when(access.requireOwner()).thenReturn(owner).thenThrow(new SecurityException("expired"));
        doAnswer(i -> {
            current = new Entry(current.draft(), State.SUBMITTING, null, false);
            throw new IllegalStateException("market moved");
        }).when(access).requireTradable(any(), any());
        assertThrows(SecurityException.class, () -> service.submit(id, terms, true));
        verify(journal).checkFailed(id, CheckFailure.SESSION);
        verify(journal, times(1)).checkFailed(eq(id), any());
        verify(gateway, never()).submit(any());
    }

    @Test void securityFailureCannotBeMaskedAsDuplicate() {
        doAnswer(i -> {
            current = new Entry(current.draft(), State.SUBMITTING, null, false);
            throw new SecurityException("revoked");
        }).when(access).requireTradable(any(), any());
        assertThrows(SecurityException.class, () -> service.submit(id, terms, true));
        verify(journal).checkFailed(id, CheckFailure.TRADABILITY);
        verify(journal, never()).checkFailed(id, CheckFailure.DUPLICATE_CLAIM);
        verify(gateway, never()).submit(any());
    }

    @Test void duplicateAuditFailureDoesNotProduceASecondMisleadingEvent() {
        service.submit(id, terms, true);
        doThrow(new IllegalStateException("journal unavailable")).when(journal)
                .checkFailed(id, CheckFailure.DUPLICATE_CLAIM);
        assertThrows(IllegalStateException.class, () -> service.submit(id, terms, true));
        verify(journal, times(1)).checkFailed(eq(id), any());
        verify(gateway).submit(any());
    }

    @Test void marketGateOrMissingConfirmationPreventsSubmission() {
        assertThrows(IllegalStateException.class, () -> service.submit(id, terms, false));
        doThrow(new IllegalStateException()).when(access).requireTradable(any(), any());
        assertThrows(IllegalStateException.class, () -> service.submit(id, terms, true));
        verify(journal, never()).claim(any(), any());
        verify(gateway, never()).submit(any());
    }
}
