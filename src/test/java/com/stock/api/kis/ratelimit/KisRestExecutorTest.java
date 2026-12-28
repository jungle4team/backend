package com.stock.api.kis.ratelimit;

import com.stock.api.kis.ratelimit.KisRestExecutor.Policy;
import com.stock.api.kis.ratelimit.KisRestExecutor.QueueTimeout;
import com.stock.api.kis.ratelimit.KisRestExecutor.RateLimited;
import com.stock.api.kis.ratelimit.KisRestExecutor.Ticket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static com.stock.api.kis.ratelimit.KisRestExecutor.Priority.*;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
class KisRestExecutorTest {
    private static final Duration WINDOW = Duration.ofSeconds(10);
    private static final Duration WAIT = Duration.ofMinutes(5);
    private static final Policy SINGLE = new Policy(1, WINDOW, 4, WINDOW);
    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 1_000_000);
    private final LinkedBlockingQueue<String> calls = new LinkedBlockingQueue<>();
    private final KisRestExecutor executor = new KisRestExecutor(Map.of(
            "a", SINGLE, "b", new Policy(2, WINDOW, 32, Duration.ofSeconds(15))), now::get);

    @AfterEach void close() { executor.close(); }

    private void advance(Duration delta) {
        now.addAndGet(delta.toNanos());
        executor.clockAdvanced();
    }

    private Ticket<String> query(String alias, String name) {
        return executor.submit(alias, QUERY, WAIT, () -> completedFuture(recordCall(name)));
    }

    private String recordCall(String name) {
        calls.add(name);
        return name;
    }

    private static Throwable failure(Ticket<?> ticket) {
        return assertThrows(CompletionException.class, () -> ticket.result().toCompletableFuture().join()).getCause();
    }

    @Test void ordersOvertakeWaitingQueriesWithFifoWithinEachPriority() throws Exception {
        query("a", "initial").result().toCompletableFuture().get();
        assertEquals("initial", calls.take());
        var q1 = query("a", "q1");
        var o1 = executor.submit("a", ORDER, WAIT, () -> completedFuture(recordCall("o1")));
        var q2 = query("a", "q2");
        var o2 = executor.submit("a", ORDER, WAIT, () -> completedFuture(recordCall("o2")));
        for (var expected : List.of(o1, o2, q1, q2)) {
            advance(WINDOW);
            assertEquals(calls.take(), expected.result().toCompletableFuture().get());
        }
    }

    @Test void slidingWindowReleasesEachSlotSeparatelyAcrossClockWrap() throws Exception {
        query("b", "first").result().toCompletableFuture().get();
        assertEquals("first", calls.take());
        advance(Duration.ofSeconds(3));
        query("b", "second").result().toCompletableFuture().get();
        assertEquals("second", calls.take());
        var before = executor.submit("b", ORDER, Duration.ofSeconds(7).minusNanos(1),
                () -> completedFuture(recordCall("early")));
        query("b", "third");
        advance(Duration.ofSeconds(7).minusNanos(1));
        assertInstanceOf(QueueTimeout.class, failure(before));
        assertTrue(calls.isEmpty());
        advance(Duration.ofNanos(1));
        assertEquals("third", calls.take());
        var boundary = executor.submit("b", ORDER, Duration.ofSeconds(3),
                () -> completedFuture(recordCall("expired")));
        query("b", "fourth");
        advance(Duration.ofSeconds(3));
        assertInstanceOf(QueueTimeout.class, failure(boundary));
        assertEquals("fourth", calls.take());
    }

    @Test void fullQueueRejectsAndCancellationImmediatelyReleasesCapacity() throws Exception {
        query("a", "initial").result().toCompletableFuture().get();
        assertEquals("initial", calls.take());
        var cancelled = query("a", "cancelled");
        for (int i = 0; i < 3; i++) query("a", "waiting");
        assertThrows(RejectedExecutionException.class, () -> query("a", "overflow"));
        assertTrue(cancelled.cancel());
        assertFalse(cancelled.cancel());
        assertInstanceOf(CancellationException.class, failure(cancelled));
        query("a", "replacement");
        advance(WINDOW);
        assertEquals("waiting", calls.take());
    }

    @Test void concurrentCallersShareBudgetWhileOtherAliasProgresses() throws Exception {
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var submissions = IntStream.range(0, 16).mapToObj(i -> pool.submit(() -> {
                gate.await();
                return executor.submit("b", i % 2 == 0 ? ORDER : QUERY, WINDOW,
                        () -> completedFuture(recordCall("shared")));
            })).toList();
            gate.countDown();
            for (var submission : submissions) submission.get();
            assertEquals("shared", calls.take());
            assertEquals("shared", calls.take());
            query("a", "independent");
            assertEquals("independent", calls.take());
            advance(WINDOW);
            int expired = 0;
            for (var submission : submissions) {
                try {
                    submission.get().result().toCompletableFuture().join();
                } catch (CompletionException error) {
                    assertInstanceOf(QueueTimeout.class, error.getCause());
                    expired++;
                }
            }
            assertEquals(14, expired);
            assertTrue(calls.isEmpty());
        }
    }

    @Test void http429PausesOnlyAffectedAliasAndExpiresQueriesBehindOrders() throws Exception {
        var limited = executor.submit("b", QUERY, WAIT, () -> {
            RateLimited.check(429, null);
            return completedFuture("unreachable");
        });
        assertInstanceOf(RateLimited.class, failure(limited));
        executor.submit("b", ORDER, WAIT, () -> completedFuture(recordCall("order")));
        var shortWait = Duration.ofSeconds(15).minusNanos(1);
        var behind = executor.submit("b", QUERY, shortWait, () -> completedFuture(recordCall("late")));
        query("a", "unaffected");
        assertEquals("unaffected", calls.take());
        advance(shortWait);
        assertInstanceOf(QueueTimeout.class, failure(behind));
        assertTrue(calls.isEmpty());
        advance(Duration.ofNanos(1));
        assertEquals("order", calls.take());
    }

    @Test void wrappedKisLimitExtendsCooldownFromLatestResponse() throws Exception {
        var response = new CompletableFuture<String>();
        var first = executor.submit("b", ORDER, WAIT, () -> response.thenApply(code -> {
            RateLimited.check(200, code);
            return code;
        }));
        // Wait for both dispatches before advancing the clock.
        var second = executor.submit("b", QUERY, WAIT, () -> CompletableFuture.failedFuture(new RateLimited()));
        assertInstanceOf(RateLimited.class, failure(second));
        advance(WINDOW);
        response.complete("EGW00201");
        assertInstanceOf(RateLimited.class, failure(first));
        var probe = executor.submit("b", QUERY, WINDOW, () -> completedFuture(recordCall("early")));
        query("b", "after");
        advance(WINDOW);
        assertInstanceOf(QueueTimeout.class, failure(probe));
        assertTrue(calls.isEmpty());
        advance(Duration.ofSeconds(5));
        assertEquals("after", calls.take());
    }

    @Test void unknownOrderIsNeverRetriedAndStillConsumesBudget() throws Exception {
        var unknown = new TimeoutException("acceptance unknown");
        var order = executor.submit("a", ORDER, WAIT, () -> {
            recordCall("sent");
            return CompletableFuture.failedFuture(unknown);
        });
        assertSame(unknown, failure(order));
        assertEquals("sent", calls.take());
        var probe = executor.submit("a", QUERY, WINDOW, () -> completedFuture(recordCall("early")));
        query("a", "next");
        advance(WINDOW);
        assertInstanceOf(QueueTimeout.class, failure(probe));
        assertEquals("next", calls.take());
        assertTrue(calls.isEmpty());
    }

    @Test void shutdownCancelsOnlyQueuedWorkAndPreservesOutstandingOrder() throws Exception {
        var response = new CompletableFuture<String>();
        var order = executor.submit("a", ORDER, WAIT, () -> {
            recordCall("sent");
            return response;
        });
        assertEquals("sent", calls.take());
        assertFalse(order.cancel());
        var pending = query("a", "never");
        executor.close();
        assertInstanceOf(CancellationException.class, failure(pending));
        assertThrows(RejectedExecutionException.class, () -> query("b", "closed"));
        var unknown = new TimeoutException("acceptance unknown");
        response.completeExceptionally(unknown);
        assertSame(unknown, failure(order));
        assertTrue(calls.isEmpty());
    }

    @Test void delayBetweenClaimAndSendCannotReleaseBudgetEarly() throws Exception {
        var caller = Thread.currentThread();
        var checked = new CountDownLatch(1);
        var armed = new AtomicBoolean();
        try (var rest = new KisRestExecutor(Map.of("a", SINGLE), () -> {
            long time = now.get();
            if (armed.get() && Thread.currentThread() != caller) checked.countDown();
            return time;
        })) {
            var first = rest.submit("a", ORDER, WAIT, () -> {
                now.addAndGet(WINDOW.toNanos()); // Simulate preemption before HTTP handoff.
                return completedFuture("sent");
            });
            assertEquals("sent", first.result().toCompletableFuture().get());
            armed.set(true);
            var second = rest.submit("a", ORDER, WINDOW, () -> completedFuture(recordCall("early")));
            checked.await(); // Worker has sampled time for the second claim.
            now.addAndGet(WINDOW.toNanos());
            rest.clockAdvanced();
            assertInstanceOf(QueueTimeout.class, failure(second));
            assertTrue(calls.isEmpty());
        }
    }

    // Pause one lane outside its locks so a response can arrive between selection and handoff.
    private static final class PauseHandoff implements Runnable {
        private int skip;
        private final CompletableFuture<Thread> selected = new CompletableFuture<>();
        private final CompletableFuture<Void> resume = new CompletableFuture<>();

        PauseHandoff(int skip) { this.skip = skip; }

        @Override public void run() {
            if (skip-- == 0) {
                selected.complete(Thread.currentThread());
                resume.join();
            }
        }
    }

    @Test void closeCancelsSelectedOrderBeforeHandoff() throws Exception {
        var pause = new PauseHandoff(0);
        try (var rest = new KisRestExecutor(Map.of("a", SINGLE), now::get, pause)) {
            var order = rest.submit("a", ORDER, WAIT, () -> completedFuture(recordCall("never")));
            try {
                pause.selected.get();
                rest.close();
                assertInstanceOf(CancellationException.class, failure(order));
                assertFalse(order.cancel());
            } finally {
                pause.resume.complete(null);
            }
            pause.selected.get().join();
            assertTrue(calls.isEmpty());
        }
    }

    @Test void cooldownAfterSelectionExpiresOrderWithoutSending() throws Exception {
        var pause = new PauseHandoff(1);
        var response = new CompletableFuture<String>();
        var policy = new Policy(4, WINDOW, 4, WINDOW);
        try (var rest = new KisRestExecutor(Map.of("a", policy), now::get, pause)) {
            var first = rest.submit("a", ORDER, WAIT, () -> response);
            var order = rest.submit("a", ORDER, Duration.ofSeconds(2), () -> completedFuture(recordCall("order")));
            try {
                pause.selected.get();
                response.completeExceptionally(new RateLimited());
                assertInstanceOf(RateLimited.class, failure(first));
            } finally {
                pause.resume.complete(null);
            }
            // Force a queue pass while the original order is still within its deadline.
            var probe = rest.submit("a", QUERY, Duration.ofSeconds(1), () -> completedFuture(recordCall("query")));
            now.addAndGet(Duration.ofSeconds(1).toNanos());
            rest.clockAdvanced();
            assertInstanceOf(QueueTimeout.class, failure(probe));
            now.addAndGet(Duration.ofSeconds(1).toNanos());
            rest.clockAdvanced();
            assertInstanceOf(QueueTimeout.class, failure(order));
            assertTrue(calls.isEmpty());
        }
    }

    @Test void cooldownAfterSelectionRetainsQueryPositionAndOrderPriority() throws Exception {
        var pause = new PauseHandoff(1);
        var response = new CompletableFuture<String>();
        var policy = new Policy(4, WINDOW, 4, WINDOW);
        try (var rest = new KisRestExecutor(Map.of("a", policy), now::get, pause)) {
            var first = rest.submit("a", ORDER, WAIT, () -> response);
            rest.submit("a", QUERY, WAIT, () -> completedFuture(recordCall("first query")));
            try {
                pause.selected.get();
                response.completeExceptionally(new RateLimited());
                assertInstanceOf(RateLimited.class, failure(first));
                rest.submit("a", QUERY, WAIT, () -> completedFuture(recordCall("second query")));
                rest.submit("a", ORDER, WAIT, () -> completedFuture(recordCall("order")));
            } finally {
                pause.resume.complete(null);
            }
            var probe = rest.submit("a", QUERY, Duration.ofSeconds(1), () -> completedFuture(recordCall("early")));
            now.addAndGet(Duration.ofSeconds(1).toNanos());
            rest.clockAdvanced();
            assertInstanceOf(QueueTimeout.class, failure(probe));
            assertTrue(calls.isEmpty());
            now.addAndGet(Duration.ofSeconds(9).toNanos());
            rest.clockAdvanced();
            assertEquals(List.of("order", "first query", "second query"),
                    List.of(calls.take(), calls.take(), calls.take()));
        }
    }

    @Test void concurrentSubmitCancelAndCloseWaitForHandoffButNotResponse() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var response = new CompletableFuture<String>();
        var claimed = executor.submit("a", ORDER, WAIT, () -> {
            entered.countDown();
            release.join();
            recordCall("claimed");
            return response;
        });
        entered.await();
        var queued = executor.submit("a", ORDER, WAIT, () -> completedFuture(recordCall("queued")));
        var shutdownSignal = query("a", "never");
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var cancel = pool.submit(() -> {
                gate.await();
                return queued.cancel();
            });
            var submit = pool.submit(() -> {
                gate.await();
                try {
                    return executor.submit("a", ORDER, WAIT, () -> completedFuture(recordCall("new")));
                } catch (RejectedExecutionException closed) {
                    return null;
                }
            });
            var close = pool.submit(() -> {
                gate.await();
                executor.close();
                return null;
            });
            gate.countDown();
            try {
                assertInstanceOf(CancellationException.class, failure(shutdownSignal));
                assertFalse(close.isDone());
                assertFalse(claimed.cancel());
            } finally {
                release.complete(null);
            }
            close.get();
            assertFalse(response.isDone());
            assertEquals(List.of("claimed"), List.copyOf(calls));
            cancel.get();
            var late = submit.get();
            if (late != null) assertInstanceOf(CancellationException.class, failure(late));
            assertInstanceOf(CancellationException.class, failure(queued));
            assertFalse(claimed.cancel());
            assertThrows(RejectedExecutionException.class, () -> query("b", "closed"));
        }
        response.complete("accepted");
        assertEquals("accepted", claimed.result().toCompletableFuture().get());
        assertEquals(List.of("claimed"), List.copyOf(calls));
    }

    @Test void rejectsInvalidConfigurationAndUnregisteredAliases() {
        assertThrows(IllegalArgumentException.class, () -> new Policy(0, WINDOW, 1, WINDOW));
        assertThrows(IllegalArgumentException.class, () -> new Policy(1, Duration.ZERO, 1, WINDOW));
        assertThrows(IllegalArgumentException.class, () -> new Policy(1, WINDOW, 0, WINDOW));
        assertThrows(IllegalArgumentException.class, () -> new Policy(1, WINDOW, 1, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> query("unknown", "invalid"));
        assertThrows(IllegalArgumentException.class, () -> executor.submit("a", ORDER, Duration.ZERO,
                () -> completedFuture("invalid")));
    }
}
