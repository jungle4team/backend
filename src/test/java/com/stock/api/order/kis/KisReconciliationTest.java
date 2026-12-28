package com.stock.api.order.kis;

import com.stock.api.order.kis.KisOrder.*;
import com.stock.api.order.kis.KisOrderAdapter.*;
import com.stock.api.order.kis.KisOrderTransport.*;
import com.stock.api.order.kis.KisReconciliation.Snapshot;
import com.stock.api.order.port.OrderGateway.*;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KisReconciliationTest {
    private final BrokerAccount account = new BrokerAccount(1);
    private final LocalDate day = LocalDate.of(2026, 1, 5);
    private final Cash buy = new Cash(key(), day, "005930", Side.BUY, new Limit(70000), 10);
    private final Reference root = new Reference(account, day, "06010", "0000000001");
    private final Reference child = new Reference(account, day, "06011", "0000000002");
    private final Cancel cancel = new Cancel(key(), day, buy.key(), 2);
    private int sends;
    private int reads;
    private long possible = 6;
    private Response response;
    private final KisOrderAdapter adapter = new KisOrderAdapter(account,
            Clock.fixed(Instant.parse("2026-01-05T01:00:00Z"), ZoneOffset.UTC), new KisOrderTransport() {
        @Override public Available available(Reference original) {
            reads++;
            return new Available(original, possible);
        }
        @Override public Response send(Request request) {
            sends++;
            return response;
        }
    }, Set.of());

    private Key key() { return new Key(account, UUID.randomUUID()); }

    private void acceptedBuy() {
        response = new Response("0", "OK", root.branch(), root.orderNumber());
        adapter.submit(buy);
    }

    private Lookup lost(Change change) {
        acceptedBuy();
        adapter.limitRemaining(buy.key(), parent(possible, 0));
        return loseResponse(change);
    }

    private Lookup loseResponse(Change change) {
        response = null;
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(change));
        return adapter.beginReconciliation(change, child);
    }

    private Snapshot parent(long remaining, long canceled) {
        return new Snapshot(root, Optional.empty(), buy.symbol(), buy.side(), 10,
                10 - remaining - canceled, remaining, canceled, 0);
    }

    private Snapshot changed(long filled, long remaining, long canceled, long rejected) {
        return new Snapshot(child, Optional.of(root.orderNumber()), buy.symbol(), buy.side(), 2,
                filled, remaining, canceled, rejected);
    }

    private KisReconciliation pair(Snapshot order, Snapshot original) {
        return new KisReconciliation(order, Optional.of(original));
    }

    @Test void supersededAndConflictingResponsesCannotRollBackAcceptance() {
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(buy));
        var older = adapter.beginReconciliation(buy, root);
        var latest = adapter.beginReconciliation(buy, root);
        var denied = new KisReconciliation(new Snapshot(root, Optional.empty(), buy.symbol(), buy.side(),
                10, 0, 0, 0, 10), Optional.empty());
        var accepted = new KisReconciliation(parent(3, 0), Optional.empty());
        assertThrows(IllegalStateException.class, () -> adapter.reconcile(older, denied));
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(buy));
        assertEquals(new Accepted(root), adapter.reconcile(latest, accepted));
        assertThrows(IllegalStateException.class, () -> adapter.reconcile(older, denied));
        assertThrows(IllegalStateException.class, () -> adapter.reconcile(latest, denied));
        assertThrows(IllegalStateException.class, () -> adapter.beginReconciliation(buy, root));
        assertEquals(new Accepted(root), adapter.submit(buy));
        assertEquals(buy.key(), adapter.findKey(root).orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> adapter.submit(new Cancel(key(), day, buy.key(), 4)));
        assertEquals(1, sends);
        assertEquals(0, reads);
    }

    @Test void bindingCannotBeGuessedOrReassigned() {
        assertThrows(IllegalStateException.class, () -> adapter.beginReconciliation(buy, root));
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(buy));
        var different = new Cash(buy.key(), day, buy.symbol(), buy.side(), Market.INSTANCE, 10);
        assertThrows(IllegalArgumentException.class, () -> adapter.beginReconciliation(different, root));
        for (var other : List.of(new Reference(account, day.minusDays(1), root.branch(), root.orderNumber()),
                new Reference(new BrokerAccount(2), day, root.branch(), root.orderNumber())))
            assertThrows(IllegalArgumentException.class, () -> adapter.beginReconciliation(buy, other));
        var lookup = adapter.beginReconciliation(buy, root);
        assertThrows(IllegalArgumentException.class, () -> adapter.beginReconciliation(buy, child));
        var other = new Cash(key(), day, buy.symbol(), buy.side(), buy.price(), 10);
        response = new Response("0", "OK", root.branch(), root.orderNumber());
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(other));
        assertThrows(IllegalArgumentException.class, () -> adapter.beginReconciliation(other, root));
        assertTrue(adapter.findKey(root).isEmpty());
        var denied = new Snapshot(root, Optional.empty(), buy.symbol(), buy.side(), 10, 0, 0, 0, 10);
        adapter.reconcile(lookup, new KisReconciliation(denied, Optional.empty()));
        assertEquals(new ConfirmedRejection(root), adapter.submit(buy));
        assertThrows(IllegalArgumentException.class, () -> adapter.beginReconciliation(other, root));
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(other));
        assertEquals(2, sends);
    }

    @Test void childOrParentMismatchLeavesBothOrdersUntouched() {
        var lookup = lost(cancel);
        var ok = changed(0, 0, 2, 0);
        var original = parent(4, 2);
        var wrongBranch = new Reference(account, day, "06012", root.orderNumber());
        for (var bad : List.of(
                new KisReconciliation(ok, Optional.empty()),
                pair(ok, new Snapshot(wrongBranch, Optional.empty(), buy.symbol(), buy.side(), 10, 4, 4, 2, 0)),
                pair(ok, parent(5, 2)), pair(ok, parent(4, 0)), pair(changed(0, 2, 0, 0), original),
                pair(new Snapshot(child, Optional.empty(), buy.symbol(), buy.side(), 2, 0, 0, 2, 0), original),
                pair(new Snapshot(child, ok.originalNumber(), "000660", buy.side(), 2, 0, 0, 2, 0), original),
                pair(new Snapshot(child, ok.originalNumber(), buy.symbol(), Side.SELL, 2, 0, 0, 2, 0), original),
                pair(new Snapshot(child, ok.originalNumber(), buy.symbol(), buy.side(), 1, 0, 0, 1, 0), original),
                pair(new Snapshot(root, ok.originalNumber(), buy.symbol(), buy.side(), 2, 0, 0, 2, 0), original))) {
            assertThrows(IllegalArgumentException.class, () -> adapter.reconcile(lookup, bad));
            assertTrue(adapter.findKey(child).isEmpty());
            assertEquals(Unknown.INSTANCE, adapter.find(cancel.key()).orElseThrow());
            assertThrows(OutcomeUnknown.class, () -> adapter.submit(cancel));
            assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, buy.key(), 1)));
        }
        assertEquals(new Accepted(root), adapter.find(buy.key()).orElseThrow());
        assertEquals(2, sends);
        assertEquals(1, reads);
    }

    @Test void duplicateCancelConfirmationNeverSubtractsTwiceOrUnlocksLaterUnknown() throws Exception {
        var lookup = lost(cancel);
        adapter.limitRemaining(buy.key(), root, 4);
        var evidence = pair(changed(0, 0, 2, 0), parent(4, 2));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = java.util.stream.IntStream.range(0, 12)
                    .mapToObj(i -> pool.submit(() -> adapter.reconcile(lookup, evidence))).toList();
            for (var call : calls) assertEquals(new Accepted(child), call.get());
        }
        assertEquals(new Accepted(child), adapter.submit(cancel));
        assertEquals(cancel.key(), adapter.findKey(child).orElseThrow());
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, cancel.key(), 1)));
        possible = 4;
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(new Cancel(key(), day, buy.key(), 4)));
        assertEquals(new Accepted(child), adapter.reconcile(lookup, evidence));
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, buy.key(), 1)));
        assertEquals(3, sends);
        assertEquals(2, reads);
    }

    @Test void confirmedRejectionUnlocksParentWithoutRestoringFills() {
        var lookup = lost(cancel);
        adapter.limitRemaining(buy.key(), root, 5);
        var denied = changed(0, 0, 0, 2);
        assertThrows(IllegalArgumentException.class, () -> adapter.reconcile(lookup, pair(denied, parent(6, 0))));
        assertEquals(new ConfirmedRejection(child), adapter.reconcile(lookup, pair(denied, parent(5, 0))));
        assertEquals(new ConfirmedRejection(child), adapter.submit(cancel));
        assertThrows(IllegalArgumentException.class, () -> adapter.submit(new Cancel(key(), day, buy.key(), 6)));
        possible = 5;
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(new Cancel(key(), day, buy.key(), 5)));
        assertEquals(3, sends);
    }

    @Test void remainingAloneCannotEstablishExternalCancellationBaseline() {
        acceptedBuy();
        adapter.limitRemaining(buy.key(), root, 8);
        possible = 8;
        var revision = new Revise(key(), day, buy.key(), new Limit(69000), 2);
        var lookup = loseResponse(revision);
        var reported = pair(changed(2, 0, 0, 0), parent(6, 2));
        assertThrows(IllegalArgumentException.class, () -> adapter.reconcile(lookup, reported));
        // Even a full post-submit row cannot supply the missing pre-submit breakdown.
        adapter.limitRemaining(buy.key(), parent(6, 2));
        assertThrows(IllegalArgumentException.class, () -> adapter.reconcile(lookup,
                pair(changed(2, 0, 0, 0), parent(4, 4))));
        assertEquals(Unknown.INSTANCE, adapter.find(revision.key()).orElseThrow());
        assertTrue(adapter.findKey(child).isEmpty());
        assertThrows(IllegalStateException.class, () -> adapter.submit(cancel));
        assertEquals(2, sends);
        assertEquals(1, reads);
    }

    @Test void externalCancellationDoesNotCountTowardsALaterRevision() {
        acceptedBuy();
        adapter.limitRemaining(buy.key(), parent(8, 2));
        possible = 8;
        var revision = new Revise(key(), day, buy.key(), new Limit(69000), 2);
        var lookup = loseResponse(revision);
        var filled = changed(2, 0, 0, 0);
        for (long canceled : List.of(2L, 3L)) {
            assertThrows(IllegalArgumentException.class, () -> adapter.reconcile(lookup, pair(filled, parent(6, canceled))));
            assertEquals(Unknown.INSTANCE, adapter.find(revision.key()).orElseThrow());
            assertTrue(adapter.findKey(child).isEmpty());
            assertThrows(IllegalStateException.class, () -> adapter.submit(cancel));
        }
        assertEquals(2, sends);
        assertEquals(1, reads);
        var confirmed = pair(filled, parent(6, 4));
        adapter.limitRemaining(buy.key(), confirmed.original().orElseThrow());
        assertEquals(new Accepted(child), adapter.reconcile(lookup, confirmed));
        assertEquals(new Accepted(child), adapter.reconcile(lookup, confirmed));
        assertEquals(new Accepted(child), adapter.submit(revision));
        assertEquals(2, sends);
        possible = 6;
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(new Cancel(key(), day, buy.key(), 6)));
        assertEquals(3, sends);
    }

    @Test void lowerAvailableQuantityInvalidatesThePreviousBreakdown() {
        acceptedBuy();
        adapter.limitRemaining(buy.key(), parent(9, 1));
        possible = 8;
        var revision = new Revise(key(), day, buy.key(), Market.INSTANCE, 2);
        var lookup = loseResponse(revision);
        assertThrows(IllegalArgumentException.class, () -> adapter.reconcile(lookup,
                pair(changed(2, 0, 0, 0), parent(6, 4))));
        assertThrows(IllegalStateException.class, () -> adapter.submit(cancel));
        assertEquals(2, sends);
    }

    @Test void mismatchedOrRegressingDailyTotalsCannotReplaceTheBaseline() {
        acceptedBuy();
        adapter.limitRemaining(buy.key(), parent(7, 2));
        assertThrows(IllegalArgumentException.class, () -> adapter.limitRemaining(buy.key(), parent(6, 1)));
        assertThrows(IllegalArgumentException.class, () -> adapter.limitRemaining(buy.key(), parent(7, 3)));
        assertThrows(IllegalArgumentException.class, () -> adapter.limitRemaining(buy.key(),
                new Snapshot(child, Optional.empty(), buy.symbol(), buy.side(), 10, 1, 6, 3, 0)));
        possible = 7;
        var lookup = loseResponse(cancel);
        assertEquals(new Accepted(child), adapter.reconcile(lookup, pair(changed(0, 0, 2, 0), parent(5, 4))));
    }

    @Test void parentFillsCannotProveTransferToLostRevision() {
        possible = 10;
        var revision = new Revise(key(), day, buy.key(), new Limit(69000), 2);
        var lookup = lost(revision);
        var filled = changed(2, 0, 0, 0);
        for (var parent : List.of(parent(0, 0), parent(0, 1), parent(8, 0))) {
            assertThrows(IllegalArgumentException.class, () -> adapter.reconcile(lookup, pair(filled, parent)));
            assertEquals(Unknown.INSTANCE, adapter.find(revision.key()).orElseThrow());
            assertTrue(adapter.findKey(child).isEmpty());
            assertThrows(OutcomeUnknown.class, () -> adapter.submit(revision));
            assertThrows(IllegalStateException.class, () -> adapter.submit(cancel));
        }
        var confirmed = pair(filled, parent(3, 2));
        assertEquals(new Accepted(child), adapter.reconcile(lookup, confirmed));
        assertEquals(new Accepted(child), adapter.reconcile(lookup, confirmed));
        assertEquals(new Accepted(child), adapter.submit(revision));
        assertEquals(revision.key(), adapter.findKey(child).orElseThrow());
        assertEquals(2, sends);
        assertEquals(1, reads);
        // The confirmed balance already excludes the transferred shares.
        possible = 3;
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(new Cancel(key(), day, buy.key(), 3)));
        assertEquals(3, sends);
    }

    @Test void previousCancellationCannotAlsoConfirmALostRevision() {
        response = new Response("0", "OK", root.branch(), root.orderNumber());
        adapter.submit(buy);
        adapter.limitRemaining(buy.key(), parent(6, 0));
        response = new Response("0", "OK", "06012", "0000000003");
        assertInstanceOf(Accepted.class, adapter.submit(cancel));
        possible = 4;
        response = null;
        var revision = new Revise(key(), day, buy.key(), Market.INSTANCE, 2);
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(revision));
        var lookup = adapter.beginReconciliation(revision, child);
        var pending = changed(0, 2, 0, 0);
        assertThrows(IllegalArgumentException.class, () -> adapter.reconcile(lookup, pair(pending, parent(2, 2))));
        assertEquals(Unknown.INSTANCE, adapter.find(revision.key()).orElseThrow());
        assertEquals(new Accepted(child), adapter.reconcile(lookup, pair(pending, parent(2, 4))));
    }

    @Test void revisionHasIndependentRemainingCapAndCannotReopenOnReplay() {
        var revision = new Revise(key(), day, buy.key(), new Limit(69000), 2);
        var lookup = lost(revision);
        var evidence = pair(changed(1, 1, 0, 0), parent(4, 2));
        adapter.reconcile(lookup, evidence);
        assertThrows(IllegalArgumentException.class, () -> adapter.submit(new Cancel(key(), day, revision.key(), 2)));
        adapter.limitRemaining(revision.key(), child, 0);
        adapter.reconcile(lookup, evidence);
        assertThrows(IllegalArgumentException.class, () -> adapter.submit(new Cancel(key(), day, revision.key(), 1)));
        assertEquals(2, sends);
    }

    @Test void ambiguousQuantitiesCannotBeEvidence() {
        assertThrows(IllegalArgumentException.class, () -> changed(0, 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> changed(0, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> changed(Long.MAX_VALUE, 1, 2, 0));
    }
}
