package com.stock.api.kis;

import java.time.Instant;

/** Owner-scoped snapshots only. Reading status never starts a socket or a broker request. */
@FunctionalInterface
public interface ExecutionFeedStatus {
    enum Phase { IDLE, CONNECTING, SUBSCRIBED, DISCONNECTED }
    enum Rest { NOT_CHECKED, COMPLETE, INCOMPLETE, FAILED }
    record Snapshot(Phase phase, Rest reconciliation, Instant lastNoticeAt) {
        public static final Snapshot IDLE = new Snapshot(Phase.IDLE, Rest.NOT_CHECKED, null);
        public boolean connected() { return phase == Phase.SUBSCRIBED; }
    }

    boolean connected(long userId, long accountId);

    default Snapshot snapshot(long userId, long accountId) {
        return new Snapshot(connected(userId, accountId) ? Phase.SUBSCRIBED : Phase.DISCONNECTED,
                Rest.NOT_CHECKED, null);
    }
}
