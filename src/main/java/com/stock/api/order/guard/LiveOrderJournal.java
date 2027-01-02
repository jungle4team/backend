package com.stock.api.order.guard;

import com.stock.api.order.guard.LiveOrderGuard.BuyLimits;
import com.stock.api.order.guard.LiveOrderGuard.Draft;
import com.stock.api.order.guard.LiveOrderSender.Decision;
import com.stock.api.order.port.OrderGateway.Key;
import java.time.Instant;

/** Server-side state. Commits must survive process restarts and a subsequent gateway failure. */
public interface LiveOrderJournal {
    /** Atomically match the current draft, check expiry, reserve buy limits and commit SUBMITTING
     * once per draft ID and order key. Never reclaim UNKNOWN or an existing submission. */
    boolean claim(Draft draft, Instant now);

    /** Both sides must still own the exact SUBMITTING claim immediately before dispatch. */
    void requireClaim(Draft draft);

    /** Read current policy, losses and usage under the active SUBMITTING claim. Exclude only
     * this draft's reservation from used cash and count. Never reserve again. Fail on lost claim. */
    BuyLimits limitsForClaim(Draft draft);

    /** Only transition SUBMITTING before dispatch. Never release a changed or unresolved claim. */
    void blocked(Key key);

    /** Only transition SUBMITTING to UNKNOWN. Never overwrite an already committed decision. */
    void unknown(Key key);

    /** Persist the unique broker reference or explicit rejection. Acceptance is not a fill.
     * Never release a key or roll back a more recent execution report. */
    void record(Decision decision);
}
