package com.stock.api.kis.ratelimit;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One process-wide registry. Keys are configured aliases, never KIS credentials. */
public final class KisRestExecutor implements AutoCloseable {
    public enum Priority { ORDER, QUERY }

    public record Policy(int calls, Duration window, int capacity, Duration cooldown) {
        public Policy {
            if (calls <= 0 || capacity <= 0) throw new IllegalArgumentException("Invalid limit");
            positiveNanos(window);
            positiveNanos(cooldown);
        }
    }

    /** The supplier was never invoked. Transport timeouts keep their original type. */
    public static final class QueueTimeout extends TimeoutException {
        private QueueTimeout() { super("KIS queue deadline"); }
    }

    /** Throw from the response adapter before discarding HTTP status or KIS msg_cd. */
    public static final class RateLimited extends RuntimeException {
        private final int status;
        private final String code;
        public RateLimited() { this(0, null); }
        private RateLimited(int status, String code) {
            super("KIS REST rate limited");
            this.status = status;
            this.code = throughputExceeded(code) ? code : "-";
        }
        public int status() { return status; }
        public String code() { return code; }

        public static boolean throughputExceeded(String code) {
            return "EGW00201".equals(code) || "EGW00215".equals(code);
        }

        public static void check(int status, String messageCode) {
            if (status == 429 || throughputExceeded(messageCode)) throw new RateLimited(status, messageCode);
        }
    }

    private final Map<String, Lane> lanes = new HashMap<>();
    private final LongSupplier clock;
    private final Runnable beforeHandoff;
    private volatile boolean closed;

    public KisRestExecutor(Map<String, Policy> policies) {
        this(policies, System::nanoTime);
    }

    KisRestExecutor(Map<String, Policy> policies, LongSupplier clock) {
        this(policies, clock, () -> {});
    }

    KisRestExecutor(Map<String, Policy> policies, LongSupplier clock, Runnable beforeHandoff) {
        this.beforeHandoff = Objects.requireNonNull(beforeHandoff);
        this.clock = Objects.requireNonNull(clock);
        if (policies.isEmpty()) throw new IllegalArgumentException("Missing policies");
        policies.forEach((alias, policy) -> {
            if (alias.isBlank()) throw new IllegalArgumentException("Missing alias");
            lanes.put(alias, new Lane(Objects.requireNonNull(policy)));
        });
        lanes.values().forEach(lane -> Thread.startVirtualThread(lane::run));
    }

    Policy policy(String alias) {
        Lane lane = lanes.get(alias);
        if (lane == null) throw new IllegalArgumentException("Unknown KIS alias");
        return lane.policy;
    }

    /** Start exactly one non-blocking HTTP exchange per supplier invocation. */
    public <T> Ticket<T> submit(String alias, Priority priority, Duration maxWait,
            Supplier<? extends CompletionStage<T>> start) {
        Lane lane = lanes.get(alias);
        if (lane == null) throw new IllegalArgumentException("Unknown KIS alias");
        var ticket = new Ticket<>(lane, clock.getAsLong() + positiveNanos(maxWait),
                Objects.requireNonNull(start), false);
        lane.enqueue(Objects.requireNonNull(priority), ticket);
        return ticket;
    }

    /** Reserve one order slot before the guard samples its final time-sensitive inputs. */
    OrderPermit reserve(String alias, Duration wait, Duration lifetime) {
        Lane lane = Objects.requireNonNull(lanes.get(alias));
        long ttl = positiveNanos(lifetime);
        Ticket<OrderPermit> ticket = new Ticket<>(lane, clock.getAsLong() + positiveNanos(wait), () -> {
            OrderPermit permit = new OrderPermit(lane, clock.getAsLong() + ttl);
            synchronized (lane) { lane.reserved.add(permit); }
            return CompletableFuture.completedFuture(permit);
        }, true);
        lane.enqueue(Priority.ORDER, ticket);
        return ticket.result.join();
    }

    /** Only the reservation check can certify that the POST supplier was never invoked. */
    public static final class PermitUnavailable extends RejectedExecutionException {
        private PermitUnavailable() { super("Order permit unavailable"); }
    }

    final class OrderPermit implements AutoCloseable {
        private final Lane lane;
        private final long deadline;

        private OrderPermit(Lane lane, long deadline) {
            this.lane = lane;
            this.deadline = deadline;
        }

        // No asynchronous queue after final validation. A cooldown or expired lease blocks submission.
        <T> CompletionStage<T> dispatch(Supplier<CompletionStage<T>> start) {
            lane.handoff.lock();
            try {
                synchronized (lane) {
                    long now = clock.getAsLong();
                    if (closed || deadline - now <= 0 || lane.resumeAt - now > 0 || !lane.reserved.remove(this))
                        throw new PermitUnavailable();
                    // Keep the slot occupied until the request is actually handed off.
                    lane.inFlight++;
                }
                CompletionStage<T> response;
                try {
                    response = start.get();
                } finally {
                    synchronized (lane) {
                        lane.handoffs.addLast(clock.getAsLong());
                        lane.inFlight--;
                        lane.notifyAll();
                    }
                }
                return response.whenComplete((result, failure) -> {
                    if (rateLimited(failure)) lane.coolDown();
                });
            } finally {
                lane.handoff.unlock();
            }
        }

        @Override public void close() {
            synchronized (lane) {
                if (lane.reserved.remove(this)) lane.notifyAll();
            }
        }
    }

    private static boolean rateLimited(Throwable error) {
        while (error instanceof CompletionException || error instanceof ExecutionException)
            error = error.getCause();
        return error instanceof RateLimited;
    }

    private static long positiveNanos(Duration duration) {
        long nanos = duration.toNanos();
        if (nanos <= 0) throw new IllegalArgumentException("Expected positive duration");
        return nanos;
    }

    public final class Ticket<T> {
        private final Lane lane;
        private final long deadline;
        private final boolean reservation;
        private final Supplier<? extends CompletionStage<T>> start;
        private final CompletableFuture<T> result = new CompletableFuture<>();

        private Ticket(Lane lane, long deadline, Supplier<? extends CompletionStage<T>> start, boolean reservation) {
            this.reservation = reservation;
            this.lane = lane;
            this.deadline = deadline;
            this.start = start;
        }

        public CompletionStage<T> result() { return result.minimalCompletionStage(); }

        /** Only work that has not crossed the handoff boundary can be cancelled. */
        public boolean cancel() {
            synchronized (lane) {
                if (!lane.orders.remove(this) && !lane.queries.remove(this)) return false;
                lane.notifyAll();
            }
            return result.cancel(false);
        }

        private void dispatch(ArrayDeque<Ticket<?>> queue) {
            try {
                beforeHandoff.run();
                CompletionStage<T> response;
                lane.handoff.lock();
                try {
                    synchronized (lane) {
                        if (closed || queue.peekFirst() != this) return;
                        long now = clock.getAsLong();
                        // A prior response can start a cooldown after take(). Keep the
                        // ticket in its original FIFO slot and let take() wake on expiry.
                        if (deadline - now > 0 && lane.resumeAt - now > 0) return;
                        queue.removeFirst();
                        if (deadline - now <= 0) throw new QueueTimeout();
                    }
                    response = reservation ? start.get() : startAndCharge();
                } finally {
                    lane.handoff.unlock();
                }
                // Even an already completed response can run user callbacks inline.
                response.whenComplete(this::finish);
            } catch (Throwable error) {
                finish(null, error);
            }
        }

        private CompletionStage<T> startAndCharge() {
            try {
                return start.get();
            } finally {
                // A synchronous send failure also consumes a slot.
                synchronized (lane) { lane.handoffs.addLast(clock.getAsLong()); }
            }
        }

        private void finish(T value, Throwable error) {
            if (rateLimited(error)) lane.coolDown();
            if (error == null) result.complete(value);
            else result.completeExceptionally(error);
        }
    }

    // Wake timed waits when the test clock advances.
    void clockAdvanced() {
        for (Lane lane : lanes.values()) {
            synchronized (lane) { lane.notifyAll(); }
        }
    }

    @Override public void close() {
        closed = true;
        var pending = new ArrayList<Ticket<?>>();
        for (Lane lane : lanes.values()) {
            synchronized (lane) {
                pending.addAll(lane.orders);
                pending.addAll(lane.queries);
                lane.orders.clear();
                lane.queries.clear();
                lane.notifyAll();
            }
        }
        pending.forEach(ticket -> ticket.result.cancel(false));
        // A worker that passed the final check must return from start.get() before
        // close returns. Never hold a queue monitor or wait for the HTTP response.
        for (Lane lane : lanes.values()) {
            lane.handoff.lock();
            lane.handoff.unlock();
        }
    }

    private final class Lane {
        private final Policy policy;
        private final ReentrantLock handoff = new ReentrantLock();
        private final ArrayDeque<Long> handoffs = new ArrayDeque<>();
        private final ArrayDeque<Ticket<?>> orders = new ArrayDeque<>();
        private final ArrayDeque<Ticket<?>> queries = new ArrayDeque<>();
        private final List<OrderPermit> reserved = new ArrayList<>();
        private int inFlight;
        private long resumeAt = clock.getAsLong();

        Lane(Policy policy) { this.policy = policy; }

        synchronized void enqueue(Priority priority, Ticket<?> ticket) {
            if (closed) throw new RejectedExecutionException("KIS executor closed");
            if (orders.size() + queries.size() >= policy.capacity()) {
                throw new RejectedExecutionException("KIS queue full");
            }
            (priority == Priority.ORDER ? orders : queries).addLast(ticket);
            notifyAll();
        }

        synchronized void coolDown() {
            resumeAt = clock.getAsLong() + policy.cooldown().toNanos();
            notifyAll();
        }

        void run() {
            while (true) {
                try {
                    Runnable action = take();
                    if (action == null) return;
                    action.run();
                } catch (InterruptedException ignored) {
                    // Only close() owns shutdown. Recheck the queue.
                }
            }
        }

        // Select here, but claim only at handoff so cancellation and queue capacity stay consistent.
        private synchronized Runnable take() throws InterruptedException {
            while (!closed) {
                Ticket<?> earliest = earliestDeadline();
                if (earliest == null) {
                    wait();
                    continue;
                }
                long now = clock.getAsLong();
                long remaining = earliest.deadline - now;
                if (remaining <= 0) {
                    if (!orders.remove(earliest)) queries.remove(earliest);
                    return () -> earliest.result.completeExceptionally(new QueueTimeout());
                }
                long delay = delay(now);
                if (delay > 0) {
                    TimeUnit.NANOSECONDS.timedWait(this, Math.min(delay, remaining));
                    continue;
                }
                var queue = orders.isEmpty() ? queries : orders;
                var next = queue.getFirst();
                return () -> next.dispatch(queue);
            }
            return null;
        }

        private Ticket<?> earliestDeadline() {
            Ticket<?> earliest = null;
            for (var queue : List.of(orders, queries)) {
                for (var ticket : queue) {
                    if (earliest == null || ticket.deadline - earliest.deadline < 0) earliest = ticket;
                }
            }
            return earliest;
        }

        private long delay(long now) {
            long window = policy.window().toNanos();
            while (!handoffs.isEmpty() && now - handoffs.getFirst() >= window) handoffs.removeFirst();
            reserved.removeIf(p -> p.deadline - now <= 0);
            long budget = 0;
            if (handoffs.size() + reserved.size() + inFlight >= policy.calls()) {
                budget = handoffs.isEmpty() ? Long.MAX_VALUE : window - (now - handoffs.getFirst());
                for (var permit : reserved) budget = Math.min(budget, permit.deadline - now);
            }
            return Math.max(budget, resumeAt - now);
        }
    }
}
