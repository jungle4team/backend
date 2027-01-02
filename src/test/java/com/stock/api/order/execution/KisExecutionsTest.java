package com.stock.api.order.execution;

import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.Side;
import com.stock.api.order.port.OrderGateway.State;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static com.stock.api.order.execution.ExecutionReconciler.Change.*;
import static com.stock.api.order.execution.ExecutionReconciler.Coverage.*;
import static com.stock.api.order.execution.KisExecutions.*;
import static org.junit.jupiter.api.Assertions.*;

class KisExecutionsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Scope SCOPE = new Scope(new BrokerAccount(7), LocalDate.of(2026, 6, 1));
    private static final String ACCOUNT = "0000000001";
    private static final String FRAME =
            "private^0000000001^0000123456^0000000000^02^00^00^0^005930^3^70000^091502^0^2^0^00123^10^name^0^KRX^N^^^^stock^70000";
    private static final String PAGE = """
            {"rt_cd":"0","output1":[{"ord_dt":"20260601","ord_gno_brno":"00123","odno":"0000123456",
            "orgn_odno":"0000000000","pdno":"005930","sll_buy_dvsn_cd":"02","ord_qty":"10",
            "tot_ccld_qty":"%d","rmn_qty":"%d","cnc_cfrm_qty":"%d","rjct_qty":"%d","cncl_yn":"%s"}],
            "output2":{"tot_ccld_qty":"999"}}
            """;

    private Notice parse(String frame) { return notice(SCOPE, ACCOUNT, frame); }

    private Snapshot row(long filled, long remaining, long canceled, long rejected) {
        return daily(JSON, SCOPE, PAGE.formatted(filled, remaining, canceled, rejected, canceled > 0 ? "Y" : "N")).getFirst();
    }

    private final Notice fill = parse(FRAME);
    private final ExecutionReconciler book = new ExecutionReconciler(fill.order());

    @Test void noticeBeforeLookupThenDuplicateAndDelayedReceipt() {
        assertTrue(book.accept(fill).confirmed().isEmpty());
        assertEquals(DUPLICATE, book.accept(fill).change());
        var partial = row(3, 7, 0, 0);
        assertEquals(MATCHED, book.accept(partial).coverage());
        assertEquals(State.PARTIALLY_FILLED, partial.state());
        var receipt = parse(FRAME.replace("091502^0^2^0", "091501^0^1^1"));
        assertEquals(Event.RECEIVED, receipt.event());
        assertEquals(0, receipt.quantity());
        var late = book.accept(receipt);
        assertEquals(OUT_OF_ORDER, late.change());
        assertEquals(partial, late.confirmed().orElseThrow());
    }

    @Test void sameSecondIdenticalFillsAreResolvedByDailyTotal() {
        book.accept(fill);
        book.accept(fill);
        var result = book.accept(row(6, 4, 0, 0));
        assertEquals(POSSIBLE_MISSING_NOTICE, result.coverage());
        assertEquals(6, result.confirmed().orElseThrow().filled());
        assertEquals(MATCHED, book.accept(parse(FRAME.replace("091502", "091501"))).coverage());
    }

    @Test void staleLookupAndMissingFinalNotice() {
        var open = row(0, 10, 0, 0);
        assertEquals(State.OPEN, open.state());
        book.accept(open);
        assertEquals(NOTICE_AHEAD, book.accept(fill).coverage());
        assertEquals(DUPLICATE, book.accept(open).change());
        var full = row(10, 0, 0, 0);
        assertEquals(POSSIBLE_MISSING_NOTICE, book.accept(full).coverage());
        var stale = book.accept(row(3, 7, 0, 0));
        assertEquals(STALE, stale.change());
        assertEquals(State.FILLED, stale.confirmed().orElseThrow().state());
    }

    @Test void rejectIsNotAReceiptOrFill() {
        var reject = parse(FRAME.replace("091502^0^2^0", "091502^1^1^0"));
        assertEquals(Event.REJECTED, reject.event());
        book.accept(reject);
        var rejected = row(0, 0, 0, 10);
        assertEquals(State.REJECTED, rejected.state());
        assertEquals(MATCHED, book.accept(rejected).coverage());
        assertEquals(ExecutionReconciler.Coverage.CONFLICT, book.accept(fill).coverage());
        assertEquals(rejected, book.accept(row(10, 0, 0, 0)).confirmed().orElseThrow());
    }

    @Test void originalAndChildKeepSeparateIdentities() {
        String child = FRAME.replace("0000123456^0000000000^02^00", "0000123457^0000123456^02^01")
                .replace("091502^0^2^0", "091502^0^1^2");
        var revised = parse(child);
        assertEquals(Action.UNKNOWN, revised.action());
        assertEquals(Event.CONFIRMED, revised.event());
        assertEquals(fill.order().id().number(), revised.order().original().orElseThrow());
        var cancel = parse(child.replace("^02^01^00", "^02^02^00"));
        assertEquals(Action.UNKNOWN, cancel.action());
        assertNotEquals(revised, cancel);
        assertThrows(IllegalArgumentException.class, () -> book.accept(cancel));
        var page = PAGE.formatted(0, 10, 0, 0, "N").replace("0000123456", "0000123457")
                .replace("0000000000", "0000123456");
        assertEquals(revised.order(), daily(JSON, SCOPE, page).getFirst().order());
    }

    @Test void confirmationDoesNotImplyCancellation() {
        String request = FRAME.replace("0000123456^0000000000^02^00", "0000123458^0000123456^02^02")
                .replace("091502^0^2^0", "091502^0^1^1");
        var notice = parse(request);
        var child = new ExecutionReconciler(notice.order());
        var open = new Snapshot(notice.order(), 0, 10, 0, 0);
        assertEquals(POSSIBLE_MISSING_NOTICE, child.accept(open).coverage());
        assertEquals(MATCHED, child.accept(notice).coverage());
        var confirmation = child.accept(parse(request.replace("091502^0^1^1", "091503^0^1^2")));
        assertEquals(UNRESOLVED, confirmation.coverage());
        assertEquals(open, confirmation.confirmed().orElseThrow());
        assertEquals(UNRESOLVED, child.accept(new Snapshot(notice.order(), 0, 0, 10, 0)).coverage());
    }

    @Test void noticeAfterLookupNeverAddsToConfirmedQuantity() {
        var partial = row(3, 7, 0, 0);
        book.accept(partial);
        assertEquals(partial, book.accept(fill).confirmed().orElseThrow());
        var extra = parse(FRAME.replace("091502", "091503").replace("^3^", "^8^"));
        var conflict = book.accept(extra);
        assertEquals(ExecutionReconciler.Coverage.CONFLICT, conflict.coverage());
        assertEquals(partial, conflict.confirmed().orElseThrow());
    }

    @Test void partialCancelAndIncomparableSnapshots() {
        var partial = row(3, 5, 2, 0);
        book.accept(partial);
        var conflict = book.accept(row(4, 6, 0, 0));
        assertEquals(ExecutionReconciler.Change.CONFLICT, conflict.change());
        assertEquals(partial, conflict.confirmed().orElseThrow());
        var terminal = row(4, 0, 6, 0);
        assertEquals(ADVANCED, book.accept(terminal).change());
        assertEquals(State.CANCELED, terminal.state());
        assertEquals(STALE, book.accept(partial).change());
    }

    @Test void requestCodesNeverClassifyWebsocketActions() {
        for (String code : new String[]{"", "0", "00", "1", "01", "2", "02", "99"}) {
            var notice = parse(FRAME.replace("^02^00^00", "^02^" + code + "^00"));
            assertEquals(code, notice.receiptCode());
            assertEquals(Action.UNKNOWN, notice.action());
        }
        assertEquals(Event.UNKNOWN, parse(FRAME.replace("091502^0^2^0", "091502^0^1^3")).event());
    }

    @Test void nxtBlankFlagAndAlternateQuantityNeedExplicitConsistentCounts() {
        String page = PAGE.formatted(10, 0, 0, 0, " ").replace("cnc_cfrm_qty", "cncl_cfrm_qty");
        assertEquals(State.FILLED, daily(JSON, SCOPE, page).getFirst().state());
        String both = page.replace("\"cncl_cfrm_qty\"", "\"cnc_cfrm_qty\":\"0\",\"cncl_cfrm_qty\"");
        assertEquals(State.FILLED, daily(JSON, SCOPE, both).getFirst().state());
        for (String bad : new String[]{both.replace("\"cnc_cfrm_qty\":\"0\"", "\"cnc_cfrm_qty\":\"1\""),
                page.replace("\"cncl_cfrm_qty\":\"0\"", "\"cncl_cfrm_qty\":null"),
                page.replace("\"cncl_yn\":\" \"", "\"cncl_yn\":null"),
                PAGE.formatted(4, 0, 6, 0, "").replace("cnc_cfrm_qty", "cncl_cfrm_qty"),
                PAGE.formatted(4, 0, 0, 0, "")})
            assertThrows(IllegalArgumentException.class, () -> daily(JSON, SCOPE, bad));
    }

    @Test void cancellationFlagCannotSupplyMissingQuantityOrOverrideConflicts() {
        var previous = row(4, 6, 0, 0);
        book.accept(previous);
        for (String page : new String[]{PAGE.formatted(4, 0, 0, 0, "Y"),
                PAGE.formatted(4, 0, 5, 0, "Y"), PAGE.formatted(4, 0, 6, 0, "N"),
                PAGE.formatted(4, 6, 0, 0, "Y"), PAGE.formatted(4, 0, 0, 6, "N"),
                PAGE.formatted(4, 0, 6, 0, "Y").replace("\"cnc_cfrm_qty\":\"6\",", "")}) {
            assertThrows(IllegalArgumentException.class, () -> book.accept(daily(JSON, SCOPE, page).getFirst()));
        }
        assertEquals(previous, book.accept(previous).confirmed().orElseThrow());
        assertEquals(State.CANCELED, book.accept(row(4, 0, 6, 0)).confirmed().orElseThrow().state());
    }

    @Test void accountDayBranchAndSideMustMatch() {
        assertEquals(Side.BUY, fill.order().side());
        assertThrows(IllegalArgumentException.class, () -> notice(SCOPE, "0000000002", FRAME));
        for (var scope : new Scope[]{new Scope(new BrokerAccount(8), SCOPE.day()),
                new Scope(SCOPE.account(), SCOPE.day().plusDays(1))}) {
            assertThrows(IllegalArgumentException.class, () -> book.accept(notice(scope, ACCOUNT, FRAME)));
        }
        assertThrows(IllegalArgumentException.class, () -> book.accept(parse(FRAME.replace("^00123^", "^00124^"))));
        assertThrows(IllegalArgumentException.class, () -> book.accept(parse(FRAME.replace("^02^00", "^01^00"))));
        assertThrows(IllegalArgumentException.class, () -> daily(JSON, SCOPE,
                PAGE.formatted(3, 7, 0, 0, "N").replace("20260601", "20260602")));
    }

    @Test void malformedOrFailedResponsesAreNeverEmptySuccess() {
        assertTrue(daily(JSON, SCOPE, "{\"rt_cd\":\"0\",\"output1\":[]}").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> row(9, 2, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> row(2, 1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> daily(JSON, SCOPE, "{\"rt_cd\":\"1\",\"output1\":[]}"));
        assertThrows(IllegalArgumentException.class, () -> parse(FRAME + "^"));
        assertThrows(IllegalArgumentException.class, () -> parse(FRAME.replace("091502", "240000")));
        assertThrows(IllegalArgumentException.class, () -> parse(FRAME.replace("^3^", "^11^")));
    }

    @Test void errorsAndDiagnosticsDoNotExposeInput() {
        var error = assertThrows(IllegalArgumentException.class, () -> daily(JSON, SCOPE, "{private"));
        assertNull(error.getCause());
        assertFalse(error.toString().contains("private"));
        assertFalse(fill.toString().contains(ACCOUNT));
        assertFalse(fill.toString().contains("private"));
        assertFalse(fill.toString().contains("0000123456"));
    }

    @Test void acceptedOrderCannotBecomeRejectedEvenWhenNoFillsWereReported() {
        var open = row(0, 10, 0, 0);
        book.accept(open);
        book.accept(parse(FRAME.replace("091502^0^2^0", "091502^0^1^1")));
        var conflict = book.accept(row(0, 0, 0, 10));
        assertEquals(ExecutionReconciler.Change.CONFLICT, conflict.change());
        assertEquals(ExecutionReconciler.Coverage.CONFLICT, conflict.coverage());
        assertEquals(open, conflict.confirmed().orElseThrow());
        assertEquals(ADVANCED, book.accept(row(0, 8, 2, 0)).change());
    }

    @Test void impossibleCancellationDoesNotLockInTerminalOrReducedBalance() {
        book.accept(fill);
        var conflict = book.accept(row(0, 0, 10, 0));
        assertTrue(conflict.confirmed().isEmpty());
        assertEquals(ExecutionReconciler.Coverage.CONFLICT, conflict.coverage());
        var open = row(0, 10, 0, 0);
        assertEquals(NOTICE_AHEAD, book.accept(open).coverage());
        var impossible = book.accept(row(1, 1, 8, 0));
        assertEquals(ExecutionReconciler.Change.CONFLICT, impossible.change());
        assertEquals(open, impossible.confirmed().orElseThrow());
        var valid = row(3, 0, 7, 0);
        assertEquals(valid, book.accept(valid).confirmed().orElseThrow());
    }

    @Test void lateNoticeCannotFitEvenIfSomeQuantityRemains() {
        var partial = row(1, 1, 8, 0);
        book.accept(partial);
        var result = book.accept(fill);
        assertEquals(ExecutionReconciler.Coverage.CONFLICT, result.coverage());
        assertEquals(partial, result.confirmed().orElseThrow());
    }

    @Test void rejectionAndExecutionConflictInEitherArrivalOrder() {
        var reject = parse(FRAME.replace("091502^0^2^0", "091502^1^1^0"));
        var partial = row(3, 7, 0, 0);
        book.accept(reject);
        assertTrue(book.accept(partial).confirmed().isEmpty());
        var reverse = new ExecutionReconciler(fill.order());
        reverse.accept(partial);
        assertEquals(ExecutionReconciler.Coverage.CONFLICT, reverse.accept(reject).coverage());
    }

    @Test void ambiguousQuantitiesCannotBecomeOpenOrders() {
        assertThrows(IllegalArgumentException.class, () -> row(0, 3, 0, 7));
        assertThrows(IllegalArgumentException.class, () -> daily(JSON, SCOPE, PAGE.formatted(3, 5, 2, 0, "N")));
    }

    @Test void duplicateRowsCannotChooseTerminalByPageOrder() {
        var full = PAGE.formatted(10, 0, 0, 0, "N");
        var canceled = PAGE.formatted(0, 0, 10, 0, "Y");
        var fullRow = full.substring(full.indexOf('[') + 1, full.indexOf(']'));
        var cancelRow = canceled.substring(canceled.indexOf('[') + 1, canceled.indexOf(']'));
        assertEquals(1, daily(JSON, SCOPE, full.replace("]", "," + fullRow + "]")).size());
        assertThrows(IllegalArgumentException.class, () -> daily(JSON, SCOPE, full.replace("]", "," + cancelRow + "]")));
        assertThrows(IllegalArgumentException.class, () -> daily(JSON, SCOPE, canceled.replace("]", "," + fullRow + "]")));
        var other = fullRow.replace("\"00123\"", "\"00456\"");
        assertEquals(2, daily(JSON, SCOPE, full.replace("]", "," + other + "]")).size());
    }

    @Test void repeatedJsonKeysCannotSilentlyReplaceQuantities() {
        var full = PAGE.formatted(10, 0, 0, 0, "N");
        var ambiguous = full.replace("\"tot_ccld_qty\":\"10\"", "\"tot_ccld_qty\":\"1\",\"tot_ccld_qty\":\"10\"");
        assertThrows(IllegalArgumentException.class, () -> daily(JSON, SCOPE, ambiguous));
        assertThrows(IllegalArgumentException.class, () -> daily(JSON, SCOPE, full + full));
    }

    @Test void interveningOpenLookupCannotBlockRejection() {
        book.accept(parse(FRAME.replace("091502^0^2^0", "091502^1^1^0")));
        assertTrue(book.accept(row(0, 10, 0, 0)).confirmed().isEmpty());
        assertEquals(State.REJECTED, book.accept(row(0, 0, 0, 10)).confirmed().orElseThrow().state());
    }

    @Test void everyTenShareSnapshotPairPreservesQuantitiesAndTerminalStates() {
        var snapshots = new ArrayList<Snapshot>();
        for (int filled = 0; filled <= 10; filled++) {
            for (int canceled = 0; canceled <= 10 - filled; canceled++) {
                snapshots.add(row(filled, 10 - filled - canceled, canceled, 0));
            }
        }
        snapshots.add(row(0, 0, 0, 10));
        for (var before : snapshots) {
            for (var next : snapshots) {
                var ledger = new ExecutionReconciler(before.order());
                ledger.accept(before);
                var result = ledger.accept(next);
                var after = result.confirmed().orElseThrow();
                assertTrue(after.filled() >= before.filled() && after.remaining() <= before.remaining());
                assertTrue(after.canceled() >= before.canceled() && after.rejected() >= before.rejected());
                if (before.remaining() == 0 || next.state() == State.REJECTED) assertEquals(before, after);
                if (result.change() == ADVANCED) {
                    assertEquals(next, after);
                    assertTrue(after.remaining() < before.remaining());
                } else {
                    assertEquals(before, after);
                }
            }
        }
    }

    @Test void concurrentNoticesAndLookupsRetainTheHighestCumulativeQuantity() throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var results = new ArrayList<java.util.concurrent.Future<ExecutionReconciler.Result>>();
            for (int i = 0; i < 11; i++) {
                var snapshot = row(i, 10 - i, 0, 0);
                results.add(pool.submit(() -> {
                    start.await();
                    book.accept(fill);
                    return book.accept(snapshot);
                }));
            }
            start.countDown();
            for (var result : results) {
                assertNotEquals(ExecutionReconciler.Coverage.CONFLICT, result.get().coverage());
            }
        }
        assertEquals(row(10, 0, 0, 0), book.accept(fill).confirmed().orElseThrow());
    }
}
