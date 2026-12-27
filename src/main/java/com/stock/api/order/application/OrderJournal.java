package com.stock.api.order.application;

import com.stock.api.order.port.OrderGateway.*;
import java.time.Instant;
import java.util.UUID;

/** Each mutation commits before remote I/O. Order IDs are immutable draft IDs. */
public interface OrderJournal {
    record Entry(OrderDraft draft, State state, Receipt receipt, boolean cancelPending) {}

    Entry create(OrderDraft draft);
    Entry get(UUID id);
    boolean claim(UUID id, Instant now);
    void unknown(UUID id);
    boolean beginCancel(UUID id);
    Entry record(UUID id, Receipt snapshot);
}
