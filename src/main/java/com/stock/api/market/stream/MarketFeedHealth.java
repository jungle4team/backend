package com.stock.api.market.stream;

import java.time.Instant;

/** Local observations only. Never open a socket or fetch a token from a probe. */
public interface MarketFeedHealth {
    enum State { DISABLED, NOT_CONFIGURED, IDLE, DISCONNECTED, RECOVERING, STALE, READY }
    record Snapshot(State state, Instant lastTradeAt, Instant lastBookAt) {
        public Snapshot(State state) { this(state, null, null); }
        public boolean available() { return state == State.READY || state == State.IDLE; }
    }

    Snapshot snapshot();
}
