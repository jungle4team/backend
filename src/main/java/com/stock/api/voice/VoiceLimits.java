package com.stock.api.voice;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.LongSupplier;

/** Each start opens a paid session. Counts live in this process because the backend runs as one replica. */
final class VoiceLimits {
    static final int RELAYS = 20, SOCKETS = 3, HOURLY = 10;
    private static final long HOUR = Duration.ofHours(1).toNanos();
    enum Start { ACCEPTED, IN_PROGRESS, HOURLY_LIMIT }

    private final LongSupplier ticker;
    // A stalled AI server must not occupy the request threads shared with quotes and orders.
    private final Semaphore relays = new Semaphore(RELAYS);
    private final Map<Long, Deque<Long>> starts = new HashMap<>();
    private final Set<Long> starting = new HashSet<>();

    VoiceLimits() { this(System::nanoTime); }
    VoiceLimits(LongSupplier ticker) { this.ticker = ticker; }

    boolean enter() { return relays.tryAcquire(); }
    void leave() { relays.release(); }

    synchronized Start start(long user) {
        long now = ticker.getAsLong();
        starts.values().forEach(times -> times.removeIf(at -> now - at >= HOUR));
        starts.values().removeIf(Deque::isEmpty);
        if (starting.contains(user)) return Start.IN_PROGRESS;
        var mine = starts.computeIfAbsent(user, id -> new ArrayDeque<>());
        if (mine.size() >= HOURLY) return Start.HOURLY_LIMIT;
        mine.addLast(now);
        starting.add(user);
        return Start.ACCEPTED;
    }

    /** Give the attempt back only when the AI server certainly did not open a session. */
    synchronized void finish(long user, boolean counted) {
        starting.remove(user);
        var mine = starts.get(user);
        if (!counted && mine != null) mine.pollLast();
    }
}
