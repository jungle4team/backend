package com.stock.api.order.execution;

import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.Side;
import com.stock.api.order.port.OrderGateway.State;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.stock.api.order.execution.ExecutionRecovery.*;
import static com.stock.api.order.execution.KisExecutions.*;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionRecoveryTest {
    private static final Scope DAY = new Scope(new BrokerAccount(5), LocalDate.of(2026, 6, 1));
    private static final Order ORDER = order("0000000001");
    private static final Order SECOND = order("0000000002");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ArrayDeque<Page> pages = new ArrayDeque<>();
    private final List<Cursor> requests = new ArrayList<>();
    private final List<Alert> alerts = new ArrayList<>();
    private final ExecutionRecovery recovery = new ExecutionRecovery(DAY, JSON, (scope, cursor) -> {
        assertEquals(DAY, scope);
        requests.add(cursor);
        return pages.poll();
    }, event -> alerts.add((Alert) event));

    private static Order order(String number) {
        return new Order(new Id(DAY, "00123", number), Optional.empty(), "005930", Side.BUY, 10);
    }

    private static Notice fill() {
        return notice(DAY, "0000000001",
                "private^0000000001^0000000001^0000000000^02^00^00^0^005930^3^70000^091502^0^2^0^00123^10^name^0^KRX^N^^^^stock^70000");
    }

    private static String row(Order order, int filled, int canceled, int rejected) {
        return """
                {"ord_dt":"20260601","ord_gno_brno":"00123","odno":"%s","orgn_odno":"0000000000",
                "pdno":"005930","sll_buy_dvsn_cd":"02","ord_qty":"10","tot_ccld_qty":"%d",
                "rmn_qty":"%d","cnc_cfrm_qty":"%d","rjct_qty":"%d","cncl_yn":"%s"}
                """.formatted(order.id().number(), filled, 10 - filled - canceled - rejected,
                canceled, rejected, canceled == 0 ? "N" : "Y");
    }

    private static Page page(String header, String key, String... rows) {
        return new Page(DAY, header, """
                {"rt_cd":"0","ctx_area_fk100":"filter ","ctx_area_nk100":"%s","output1":[%s]}
                """.formatted(key, String.join(",", rows)));
    }

    @Test void emptyContinuationCompletesSinglePageAndPublishesFillOnce() {
        recovery.track(ORDER);
        Page single = page("", "", row(ORDER, 3, 0, 0));
        pages.add(single);
        var report = recovery.refresh();
        assertEquals(List.of(new Cursor("", "", "")), requests);
        assertTrue(report.missing().isEmpty());
        assertEquals(ExecutionReconciler.Change.FIRST, report.results().get(ORDER.id()).change());

        pages.add(single);
        recovery.refresh();
        assertEquals(List.of(new Alert(new EventKey(ORDER.id(), Kind.FILL, 3),
                ORDER.symbol(), State.PARTIALLY_FILLED, 7)), alerts);
    }

    @Test void blankContinuationDefersMissingOrdersUntilCompleteRetry() {
        recovery.track(ORDER);
        recovery.track(SECOND);
        String partial = row(ORDER, 3, 0, 0);
        pages.add(page("", "", partial));
        var incomplete = recovery.refresh();
        assertTrue(incomplete.results().isEmpty());
        assertEquals(Set.of(SECOND.id()), incomplete.missing());
        assertTrue(alerts.isEmpty());

        pages.add(page("F", "next", partial));
        pages.add(page(" ", "", row(SECOND, 0, 0, 0)));
        var complete = recovery.refresh();
        assertTrue(complete.missing().isEmpty());
        assertEquals(ExecutionReconciler.Change.FIRST, complete.results().get(ORDER.id()).change());
        assertEquals(1, alerts.size());
    }

    @Test void nullOrUnknownContinuationCannotConfirmEvenACompleteRow() {
        recovery.track(ORDER);
        String full = row(ORDER, 10, 0, 0);
        for (var bad : List.of(page(null, "", full), page("?", "", full))) {
            pages.add(bad);
            assertThrows(IllegalStateException.class, recovery::refresh);
            assertTrue(alerts.isEmpty());
        }
    }

    @Test void reconnectRecoversBothKindsAcrossPagesWithoutDuplicateAlerts() {
        recovery.track(ORDER);
        recovery.track(SECOND);
        String partial = row(ORDER, 3, 0, 0);
        String rejection = row(SECOND, 0, 0, 10);
        pages.add(page("F", "a", partial));
        pages.add(page("M", "b", partial));
        pages.add(page("E", "", rejection));
        var report = recovery.refresh();
        assertTrue(report.missing().isEmpty());
        assertEquals(List.of(new Cursor("", "", ""), new Cursor("N", "filter ", "a"),
                new Cursor("N", "filter ", "b")), requests);
        assertEquals(List.of(new EventKey(ORDER.id(), Kind.FILL, 3), new EventKey(SECOND.id(), Kind.REJECTION, 10)),
                alerts.stream().map(Alert::key).toList());
        recovery.track(ORDER);
        pages.add(page("D", "", rejection, partial));
        recovery.refresh();
        assertEquals(2, alerts.size());
    }

    @Test void duplicatesTriggerRecheckAndOnlyNewCumulativeFillsPublish() {
        recovery.track(ORDER);
        for (int count : new int[]{0, 3, 3, 6, 3, 10, 10}) {
            pages.add(page("D", "", row(ORDER, count, 0, 0)));
            recovery.onNotice(fill());
        }
        assertEquals(7, requests.size());
        assertEquals(List.of(3L, 6L, 10L), alerts.stream().map(a -> a.key().cumulative()).toList());
        assertEquals(State.FILLED, alerts.getLast().state());
    }

    @Test void cancelOnlyStaleConflictAndMissingRowsDoNotEmit() {
        recovery.track(ORDER);
        pages.add(page("D", "", row(ORDER, 3, 0, 0)));
        recovery.refresh();
        pages.add(page("D", "", row(ORDER, 3, 7, 0)));
        recovery.refresh();
        pages.add(page("D", "", row(ORDER, 10, 0, 0)));
        assertEquals(ExecutionReconciler.Change.CONFLICT, recovery.refresh().results().get(ORDER.id()).change());
        pages.add(page("D", "", row(SECOND, 10, 0, 0)));
        assertTrue(recovery.refresh().missing().contains(ORDER.id()));
        assertEquals(1, alerts.size());
    }

    @Test void failedContinuationCannotPartiallyCommitOrPublish() {
        recovery.track(ORDER);
        String full = row(ORDER, 10, 0, 0);
        for (Page bad : List.of(page("M", "same"), page("M", " "), page("?", ""),
                page("E", "", row(ORDER, 1, 0, 0)), new Page(DAY, "E", "{\"rt_cd\":\"1\",\"output1\":[]}"),
                new Page(new Scope(new BrokerAccount(6), DAY.day()), "E", page("E", "").json()))) {
            pages.add(page("F", "same", full));
            pages.add(bad);
            assertThrows(RuntimeException.class, recovery::refresh);
            assertTrue(alerts.isEmpty());
        }
        pages.add(page("F", "next", full));
        assertThrows(IllegalStateException.class, recovery::refresh);
        pages.add(page("D", "", row(ORDER, 3, 0, 0)));
        assertEquals(ExecutionReconciler.Change.FIRST, recovery.refresh().results().get(ORDER.id()).change());
        assertEquals(3, alerts.getFirst().key().cumulative());
    }

    @Test void pageLimitNeverTreatsTruncationAsSuccess() {
        recovery.track(ORDER);
        for (int i = 0; i < 100; i++) pages.add(page("M", Integer.toString(i), row(ORDER, 3, 0, 0)));
        assertThrows(IllegalStateException.class, recovery::refresh);
        assertEquals(100, requests.size());
        assertTrue(alerts.isEmpty());
    }

    @Test void failedPublicationIsRetriedWithSameKey() {
        var retry = new ExecutionRecovery(DAY, JSON, (scope, cursor) -> page("D", "", row(ORDER, 3, 0, 0)),
                event -> {
                    alerts.add((Alert) event);
                    if (alerts.size() == 1) throw new IllegalStateException("synthetic failure");
                });
        retry.track(ORDER);
        assertThrows(IllegalStateException.class, retry::refresh);
        retry.refresh();
        retry.refresh();
        assertEquals(2, alerts.size());
        assertEquals(alerts.getFirst(), alerts.getLast());
    }

    @Test void untrackedNoticesAndMismatchedMappingsFailBeforeLookup() {
        assertThrows(IllegalArgumentException.class, () -> recovery.onNotice(fill()));
        recovery.track(ORDER);
        assertThrows(IllegalArgumentException.class, () -> recovery.track(
                new Order(ORDER.id(), Optional.empty(), "005930", Side.SELL, 10)));
        assertTrue(requests.isEmpty());
        assertFalse(page("F", "private").toString().contains("private"));
        assertFalse(new Cursor("N", "private", "private").toString().contains("private"));
    }

    private ExecutionRecovery open(Path path, ApplicationEventPublisher publisher) throws IOException {
        return ExecutionRecovery.open(DAY, JSON, (scope, cursor) -> pages.poll(), publisher, path);
    }

    @Test void missingTrackedRowDefersBatchUntilCompleteReconnect() {
        recovery.track(ORDER);
        recovery.track(SECOND);
        pages.add(page("D", "", row(ORDER, 10, 0, 0)));
        var incomplete = recovery.refresh();
        assertTrue(incomplete.results().isEmpty());
        assertTrue(incomplete.missing().contains(SECOND.id()));
        assertTrue(alerts.isEmpty());
        pages.add(page("D", "", row(ORDER, 3, 0, 0), row(SECOND, 0, 0, 0)));
        recovery.refresh();
        assertEquals(3, alerts.getFirst().key().cumulative());
    }

    @Test void emptyContinuationRestartedChainAndPaddedLoopCannotCommit() {
        recovery.track(ORDER);
        String full = row(ORDER, 10, 0, 0);
        for (var continuation : List.of(page("E", ""), page("M", "next"), page("F", "next", full),
                page("M", "same   ", full))) {
            pages.add(page("F", "same", full));
            pages.add(continuation);
            assertThrows(IllegalStateException.class, recovery::refresh);
        }
        assertTrue(alerts.isEmpty());
        pages.add(page("D", "", row(ORDER, 3, 0, 0)));
        recovery.refresh();
        assertEquals(3, alerts.getFirst().key().cumulative());
    }

    @Test void restartRestoresWatermarksRejectionsAndNotices(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("day.json");
        var complete = page("D", "", row(ORDER, 3, 0, 0), row(SECOND, 0, 0, 10));
        try (var first = open(file, event -> alerts.add((Alert) event))) {
            first.track(ORDER);
            first.track(SECOND);
            pages.add(complete);
            first.onNotice(fill());
            assertEquals(2, alerts.size());
            assertThrows(IllegalStateException.class, () -> open(file, event -> fail()));
        }
        assertFalse(Files.readString(file).contains("private"));
        try (var next = open(file, event -> alerts.add((Alert) event))) {
            next.track(ORDER);
            pages.add(complete);
            var result = next.refresh().results().get(ORDER.id());
            assertEquals(ExecutionReconciler.Change.DUPLICATE, result.change());
            assertEquals(ExecutionReconciler.Coverage.MATCHED, result.coverage());
            pages.add(page("D", "", row(ORDER, 1, 0, 0), row(SECOND, 0, 0, 0)));
            assertEquals(ExecutionReconciler.Change.STALE, next.refresh().results().get(ORDER.id()).change());
            assertEquals(2, alerts.size());
            pages.add(page("D", "", row(ORDER, 10, 0, 0), row(SECOND, 0, 0, 10)));
            next.refresh();
            assertEquals(3, alerts.size());
            assertEquals(10, alerts.getLast().key().cumulative());
        }
    }

    @Test void oneFailedOrderDoesNotBlockAnotherOrLoseLaterProgress(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("day.json");
        try (var first = open(file, event -> {
            var alert = (Alert) event;
            if (alert.key().order().equals(ORDER.id())) throw new IllegalStateException();
            alerts.add(alert);
        })) {
            first.track(ORDER);
            first.track(SECOND);
            for (int count : new int[]{3, 10}) {
                pages.add(page("D", "", row(ORDER, count, 0, 0), row(SECOND, 0, 0, 10)));
                assertThrows(IllegalStateException.class, first::refresh);
            }
            assertTrue(pages.isEmpty());
            assertEquals(1, alerts.size());
            assertEquals(Kind.REJECTION, alerts.getFirst().key().kind());
        }
        try (var retry = open(file, event -> alerts.add((Alert) event))) {
            retry.retryPending();
            retry.retryPending();
            assertEquals(List.of(10L, 3L, 10L), alerts.stream().map(a -> a.key().cumulative()).toList());
        }
        try (var restarted = open(file, event -> fail())) {
            restarted.retryPending();
        }
    }

    @Test void crashBeforeAcknowledgementReusesKeyEvenDuringLookupOutage(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("day.json");
        try (var first = open(file, event -> {
            alerts.add((Alert) event);
            throw new AssertionError("simulated interrupted delivery");
        })) {
            first.track(ORDER);
            pages.add(page("D", "", row(ORDER, 3, 0, 0)));
            assertThrows(AssertionError.class, first::refresh);
        }
        try (var retry = open(file, event -> alerts.add((Alert) event))) {
            assertThrows(IllegalStateException.class, retry::refresh);
            assertEquals(2, alerts.size());
            assertEquals(alerts.getFirst(), alerts.getLast());
            retry.retryPending();
            assertEquals(2, alerts.size());
        }
    }

    @Test void invalidOrForeignCheckpointNeverStartsEmpty(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("day.json");
        try (var first = open(file, event -> fail())) {
            first.track(ORDER);
        }
        var foreign = new Scope(new BrokerAccount(8), DAY.day());
        assertThrows(IllegalStateException.class, () ->
                ExecutionRecovery.open(foreign, JSON, (s, c) -> fail(), event -> fail(), file));
        Files.writeString(file, "{private");
        var ex = assertThrows(IllegalStateException.class, () -> open(file, event -> fail()));
        assertFalse(ex.toString().contains("private"));
        assertEquals("{private", Files.readString(file));
    }

    @Test void noticeSurvivesFailedLookupAndRestartBeforeFirstConfirmation(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("day.json");
        try (var first = open(file, event -> fail())) {
            first.track(ORDER);
            pages.add(page("F", "next", row(ORDER, 3, 0, 0)));
            assertThrows(IllegalStateException.class, () -> first.onNotice(fill()));
        }
        try (var next = open(file, event -> alerts.add((Alert) event))) {
            pages.add(page("D", "", row(ORDER, 0, 10, 0)));
            var result = next.refresh().results().get(ORDER.id());
            assertEquals(ExecutionReconciler.Change.CONFLICT, result.change());
            assertTrue(result.confirmed().isEmpty());
            pages.add(page("D", "", row(ORDER, 3, 0, 0)));
            next.refresh();
            assertEquals(1, alerts.size());
        }
    }

    @Test void failedCheckpointStopsPublicationUntilReopened(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("day.json");
        var full = page("D", "", row(ORDER, 10, 0, 0));
        try (var first = open(file, event -> fail())) {
            first.track(ORDER);
            Path backup = Files.move(file, dir.resolve("backup"));
            Files.createDirectory(file);
            pages.add(full);
            assertThrows(IllegalStateException.class, first::refresh);
            assertThrows(IllegalStateException.class, first::retryPending);
            Files.delete(file);
            Files.move(backup, file);
        }
        try (var next = open(file, event -> alerts.add((Alert) event))) {
            pages.add(full);
            next.refresh();
            assertEquals(1, alerts.size());
        }
    }

    @Test void duplicatePendingKeysInDamagedFileAreRejected(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("day.json");
        try (var first = open(file, event -> { throw new IllegalStateException(); })) {
            first.track(ORDER);
            pages.add(page("D", "", row(ORDER, 0, 0, 10)));
            assertThrows(IllegalStateException.class, first::refresh);
        }
        try (var storage = new RecoveryFile(file)) {
            var data = storage.read(DAY);
            var alert = data.pending().getFirst();
            storage.save(new RecoveryFile.Checkpoint(1, DAY, data.histories(), List.of(alert, alert)));
        }
        assertThrows(IllegalStateException.class, () -> open(file, event -> fail()));
    }
}
