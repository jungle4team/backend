package com.stock.api.order.kis;

import com.stock.api.order.kis.KisOrder.*;
import com.stock.api.order.kis.KisOrderAdapter.*;
import com.stock.api.order.kis.KisOrderTransport.*;
import com.stock.api.order.port.OrderGateway.*;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class KisOrderAdapterTest {
    private final BrokerAccount account = new BrokerAccount(1);
    private final Clock clock = Clock.fixed(Instant.parse("2026-01-04T23:59:00Z"), ZoneOffset.UTC);
    private final LocalDate day = LocalDate.of(2026, 1, 5);
    private final Key root = key();
    private final Cash buy = new Cash(new LimitOrder(root, "005930", day, Side.BUY, 70000, 10));
    private final Reference ref = new Reference(account, day, "06010", "0000000001");
    private final List<Request> sent = new ArrayList<>();
    private final List<Reference> queries = new ArrayList<>();
    private Available available = new Available(ref, 6);
    private Runnable onLookup = () -> {};
    private Supplier<Response> reply = () -> new Response("0", "OK", "06010", "%010d".formatted(sent.size()));
    private final KisOrderAdapter adapter = new KisOrderAdapter(account, clock, new KisOrderTransport() {
        @Override public Available available(Reference original) {
            queries.add(original);
            onLookup.run();
            return available;
        }
        @Override public Response send(Request request) {
            sent.add(request);
            return reply.get();
        }
    }, Set.of("DENIED"));

    private Key key() { return new Key(account, UUID.randomUUID()); }

    @ParameterizedTest
    @CsvSource({"BUY,TTTC0012U,00,70000", "BUY,TTTC0012U,01,0",
            "SELL,TTTC0011U,00,70000", "SELL,TTTC0011U,01,0"})
    void cash(Side side, String tr, String division, String price) {
        Price target = division.equals("00") ? new Limit(70000) : Market.INSTANCE;
        var order = new Cash(root, day, "005930", side, target, 10);
        assertEquals(new Accepted(ref), adapter.submit(order));
        assertEquals(root, adapter.findKey(ref).orElseThrow());
        assertTrue(adapter.findKey(new Reference(account, day.minusDays(1), ref.branch(), ref.orderNumber())).isEmpty());
        assertEquals(List.of(new Request(account, "/uapi/domestic-stock/v1/trading/order-cash", tr,
                Map.of("PDNO", "005930", "EXCG_ID_DVSN_CD", "KRX", "ORD_QTY", "10",
                        "ORD_UNPR", price, "ORD_DVSN", division, "CNDT_PRIC", "",
                        "SLL_TYPE", side == Side.SELL ? "01" : ""))), sent);
    }

    @Test void partialRevisionThenCancelRevisedOrder() {
        adapter.submit(buy);
        var revision = new Revise(key(), day, root, new Limit(69000), 4);
        var next = assertInstanceOf(Accepted.class, adapter.submit(revision)).reference();
        assertEquals(new Request(account, "/uapi/domestic-stock/v1/trading/order-rvsecncl", "TTTC0013U",
                Map.of("KRX_FWDG_ORD_ORGNO", "06010", "ORGN_ODNO", "0000000001", "ORD_DVSN", "00",
                        "RVSE_CNCL_DVSN_CD", "01", "ORD_QTY", "4", "ORD_UNPR", "69000",
                        "QTY_ALL_ORD_YN", "N", "EXCG_ID_DVSN_CD", "KRX")), sent.getLast());
        available = new Available(next, 3);
        var cancel = new Cancel(key(), day, revision.key(), 3);
        assertEquals(adapter.submit(cancel), adapter.submit(cancel));
        assertEquals(List.of(ref, next), queries);
        assertEquals(Map.of("KRX_FWDG_ORD_ORGNO", "06010", "ORGN_ODNO", "0000000002", "ORD_DVSN", "00",
                "RVSE_CNCL_DVSN_CD", "02", "ORD_QTY", "3", "ORD_UNPR", "0",
                "QTY_ALL_ORD_YN", "Y", "EXCG_ID_DVSN_CD", "KRX"), sent.getLast().fields());
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, cancel.key(), 1)));
    }

    @Test void partialCancelAndMarketRevision() {
        adapter.submit(buy);
        adapter.submit(new Cancel(key(), day, root, 2));
        assertEquals("N", sent.getLast().fields().get("QTY_ALL_ORD_YN"));
        available = new Available(ref, 4);
        adapter.submit(new Revise(key(), day, root, Market.INSTANCE, 4));
        var fields = sent.getLast().fields();
        assertEquals("Y", fields.get("QTY_ALL_ORD_YN"));
        assertEquals("01", fields.get("ORD_DVSN"));
        assertEquals("0", fields.get("ORD_UNPR"));
    }

    @Test void missingStaleOrInsufficientQuantityNeverSent() {
        adapter.submit(buy);
        var other = new Reference(account, day, "06011", ref.orderNumber());
        for (var bad : new Available[]{null, new Available(other, 5), new Available(ref, -1),
                new Available(ref, 11), new Available(ref, 2)}) {
            available = bad;
            assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, root, 3)));
        }
        assertThrows(IllegalArgumentException.class, () -> adapter.submit(new Cancel(key(), day, root, 11)));
        assertEquals(1, sent.size());
    }

    @ParameterizedTest
    @CsvSource({"0", "2"})
    void insufficientLookupStillLowersCap(long remaining) {
        adapter.submit(buy);
        available = new Available(ref, remaining);
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, root, 3)));
        available = new Available(ref, 10);
        assertThrows(IllegalArgumentException.class,
                () -> adapter.submit(new Revise(key(), day, root, new Limit(71000), 3)));
        assertEquals(List.of(ref), queries);
        assertEquals(1, sent.size());
    }

    @Test void lookupCannotReenterAndSendSameChangeTwice() {
        adapter.submit(buy);
        var change = new Cancel(key(), day, root, 2);
        onLookup = () -> {
            onLookup = () -> {};
            assertThrows(IllegalStateException.class, () -> adapter.submit(change));
        };
        assertInstanceOf(Accepted.class, adapter.submit(change));
        assertEquals(2, sent.size());
        assertEquals(List.of(ref), queries);
    }

    @Test void contradictorySuccessKeepsOriginalBlocked() {
        adapter.submit(buy);
        reply = () -> new Response("0", "DENIED", "06010", "0000000002");
        var change = new Revise(key(), day, root, Market.INSTANCE, 2);
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(change));
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(change));
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, root, 1)));
        assertEquals(2, sent.size());
    }

    @Test void childCannotReuseOriginalNumberAtAnotherBranch() {
        adapter.submit(buy);
        reply = () -> new Response("0", "OK", "06011", ref.orderNumber());
        var change = new Cancel(key(), day, root, 2);
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(change));
        assertEquals(Unknown.INSTANCE, adapter.find(change.key()).orElseThrow());
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, root, 1)));
        assertEquals(2, sent.size());
    }

    @Test void failedLookupLeavesNoAttemptOrBusyFlag() {
        adapter.submit(buy);
        var change = new Cancel(key(), day, root, 2);
        onLookup = () -> { throw new IllegalStateException("lookup failed"); };
        assertThrows(IllegalStateException.class, () -> adapter.submit(change));
        assertTrue(adapter.find(change.key()).isEmpty());
        assertEquals(1, sent.size());
        onLookup = () -> {};
        assertInstanceOf(Accepted.class, adapter.submit(new Cancel(key(), day, root, 2)));
    }

    @Test void confirmedRemainingOnlyTightensMatchedOrder() {
        adapter.submit(buy);
        var revision = new Revise(key(), day, root, new Limit(69000), 4);
        var child = assertInstanceOf(Accepted.class, adapter.submit(revision)).reference();
        assertThrows(IllegalArgumentException.class, () -> adapter.limitRemaining(root, child, 0));
        assertThrows(IllegalArgumentException.class, () -> adapter.limitRemaining(root, ref, -1));
        adapter.limitRemaining(revision.key(), child, 1);
        adapter.limitRemaining(revision.key(), child, 1);
        assertThrows(IllegalArgumentException.class, () -> adapter.limitRemaining(revision.key(), child, 4));
        assertThrows(IllegalArgumentException.class,
                () -> adapter.submit(new Cancel(key(), day, revision.key(), 2)));
        available = new Available(ref, 2);
        assertInstanceOf(Accepted.class, adapter.submit(new Cancel(key(), day, root, 2)));
        assertEquals(List.of(ref, ref), queries);
    }

    @Test void confirmedParentBalanceDoesNotResolveUnknownRevision() {
        adapter.submit(buy);
        reply = () -> null;
        var revision = new Revise(key(), day, root, new Limit(71000), 2);
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(revision));
        adapter.limitRemaining(root, ref, 4);
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(revision));
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, root, 1)));
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, revision.key(), 1)));
        assertEquals(2, sent.size());
        assertEquals(List.of(ref), queries);
    }

    @Test void fullCancelLeavesNoCapacityEvenIfLookupIsStale() {
        adapter.submit(buy);
        adapter.submit(new Cancel(key(), day, root, 6));
        assertThrows(IllegalArgumentException.class, () -> adapter.submit(new Cancel(key(), day, root, 1)));
        assertEquals(2, sent.size());
        assertEquals(List.of(ref), queries);
    }

    @Test void deniedChangeDoesNotConsumeAvailableQuantity() {
        adapter.submit(buy);
        reply = () -> new Response("1", "DENIED", null, null);
        assertEquals(new Rejected("DENIED"), adapter.submit(new Cancel(key(), day, root, 6)));
        reply = () -> new Response("0", "OK", ref.branch(), "0000000003");
        assertInstanceOf(Accepted.class, adapter.submit(new Cancel(key(), day, root, 6)));
        assertEquals(List.of(ref, ref), queries);
    }

    @Test void invalidOrUnsupportedBeforeIO() {
        var virtual = new Key(new VirtualAccount(UUID.randomUUID()), UUID.randomUUID());
        var other = new Key(new BrokerAccount(2), UUID.randomUUID());
        assertThrows(UnsupportedOrder.class, () -> new Cash(virtual, day, "005930", Side.BUY, Market.INSTANCE, 1));
        assertThrows(UnsupportedOrder.class, () -> adapter.submit(new Cash(other, day, "005930", Side.BUY, Market.INSTANCE, 1)));
        assertThrows(IllegalArgumentException.class, () -> new Cancel(key(), day, other, 1));
        assertThrows(IllegalArgumentException.class, () -> new Cancel(root, day, root, 1));
        assertThrows(IllegalArgumentException.class, () -> new Cancel(key(), day, root, 0));
        assertThrows(IllegalArgumentException.class, () -> new Limit(0));
        assertThrows(IllegalArgumentException.class, () -> adapter.submit(new Cancel(key(), day.minusDays(1), root, 1)));
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, root, 1)));
        assertTrue(queries.isEmpty());
        assertTrue(sent.isEmpty());
    }

    @Test void rejectionCachedAndConflictsPrevented() {
        reply = () -> new Response("1", "DENIED", null, null);
        assertEquals(new Rejected("DENIED"), adapter.submit(buy));
        assertEquals(new Rejected("DENIED"), adapter.submit(buy));
        assertThrows(IllegalArgumentException.class, () -> adapter.submit(new Cash(root, day, "005930", Side.BUY, Market.INSTANCE, 10)));
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Cancel(key(), day, root, 1)));
        assertEquals(1, sent.size());
    }

    @Test void ambiguousResponsesNeverResent() {
        for (Response bad : new Response[]{null, new Response("0", "OK", null, null),
                new Response("0", "OK", "06010", "0"), new Response("1", "UNKNOWN", null, null),
                new Response("1", "DENIED", ref.branch(), ref.orderNumber())}) {
            reply = () -> bad;
            var order = new Cash(key(), day, "005930", Side.SELL, Market.INSTANCE, 3);
            int count = sent.size();
            assertThrows(OutcomeUnknown.class, () -> adapter.submit(order));
            assertEquals(Unknown.INSTANCE, adapter.find(order.key()).orElseThrow());
            assertThrows(OutcomeUnknown.class, () -> adapter.submit(order));
            assertEquals(count + 1, sent.size());
        }
    }

    @Test void lostChangeBlocksFurtherChangesEvenWithNewKey() {
        adapter.submit(buy);
        reply = () -> { throw new IllegalStateException("sensitive"); };
        var cancel = new Cancel(key(), day, root, 3);
        assertNull(assertThrows(OutcomeUnknown.class, () -> adapter.submit(cancel)).getCause());
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(cancel));
        assertThrows(IllegalStateException.class, () -> adapter.submit(new Revise(key(), day, root, Market.INSTANCE, 1)));
        assertEquals(new Accepted(ref), adapter.find(root).orElseThrow());
        assertEquals(2, sent.size());
    }

    @Test void duplicateBrokerReferenceDoesNotOverwriteOriginal() {
        adapter.submit(buy);
        reply = () -> new Response("0", "OK", ref.branch(), ref.orderNumber());
        assertThrows(OutcomeUnknown.class, () -> adapter.submit(new Cancel(key(), day, root, 2)));
        assertEquals(root, adapter.findKey(ref).orElseThrow());
    }

    @Test void concurrentDuplicatesSendOnce() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = java.util.stream.IntStream.range(0, 20)
                    .mapToObj(i -> executor.submit(() -> adapter.submit(buy))).toList();
            for (var call : calls) assertEquals(new Accepted(ref), call.get());
        }
        assertEquals(1, sent.size());
    }
}
