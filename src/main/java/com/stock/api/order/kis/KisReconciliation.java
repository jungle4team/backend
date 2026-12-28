package com.stock.api.order.kis;

import com.stock.api.order.kis.KisOrderTransport.Reference;
import com.stock.api.order.port.OrderGateway.Side;
import java.util.Objects;
import java.util.Optional;

/** Latest verified daily snapshots from one completed F lookup. Never populate from notices. */
public record KisReconciliation(Snapshot order, Optional<Snapshot> original) {
    public KisReconciliation {
        Objects.requireNonNull(order);
        Objects.requireNonNull(original);
    }

    public record Snapshot(Reference reference, Optional<String> originalNumber, String symbol, Side side,
                           long quantity, long filled, long remaining, long canceled, long rejected) {
        public Snapshot {
            Objects.requireNonNull(reference);
            Objects.requireNonNull(originalNumber);
            Objects.requireNonNull(symbol);
            Objects.requireNonNull(side);
            if (quantity <= 0 || filled < 0 || filled > quantity || remaining < 0 || remaining > quantity - filled
                    || canceled < 0 || canceled > quantity - filled - remaining
                    || rejected != quantity - filled - remaining - canceled
                    || (rejected != 0 && rejected != quantity))
                throw new IllegalArgumentException("Inconclusive broker quantities");
        }

        boolean denied() { return rejected == quantity; }
    }
}
