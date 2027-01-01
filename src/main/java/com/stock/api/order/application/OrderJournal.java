package com.stock.api.order.application;

import com.stock.api.order.port.OrderGateway.*;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Each mutation commits before remote I/O. Order IDs are immutable draft IDs. */
public interface OrderJournal {
    record Entry(OrderDraft draft, State state, Receipt receipt, boolean cancelPending) {}

    /** Only committed status events for one owned order. Sequence numbers are local to that order. */
    record StatusEvent(long sequence, State state, Instant recordedAt, Rejection rejection) {}

    List<StatusEvent> events(UUID id);

    enum CheckFailure {
        INVALID_TERMS, CONFIRMATION, EXPIRED, TRADING_DAY, BALANCE, INSUFFICIENT_CASH, INSUFFICIENT_QUANTITY,
        TRADABILITY, SESSION, DUPLICATE_CLAIM, KEY_CONFLICT
    }

    /** Only fixed reason codes are stored. Older in-memory journals have no audit store. */
    default void checkFailed(UUID id, CheckFailure reason) {}

    /** Fast path for a replay before reading a new balance. create still arbitrates concurrent inserts. */
    default Optional<Entry> existing(Key key) { return Optional.empty(); }

    Entry create(OrderDraft draft);
    Entry get(UUID id);
    boolean claim(UUID id, Instant now);
    void unknown(UUID id);
    /** A delayed response must not clear a more recent cancellation. */
    Optional<Long> beginCancel(UUID id);
    void cancelUnknown(UUID id, long attempt);
    Optional<Long> recoverableCancel(UUID id);
    Entry record(UUID id, Receipt snapshot, Optional<Long> lookupAttempt);
    default Entry record(UUID id, Receipt snapshot) {
        return record(id, snapshot, Optional.empty());
    }
}
