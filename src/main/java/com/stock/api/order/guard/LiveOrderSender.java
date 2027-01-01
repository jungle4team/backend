package com.stock.api.order.guard;

import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.LimitOrder;
import java.util.Objects;
import java.util.function.Function;

/** Resolve the server's shared, account-bound adapter. Never route through a virtual gateway. */
public interface LiveOrderSender {
    Channel channel(BrokerAccount account);

    /** monitor must be the adapter instance whose submit is synchronized. Reserve after broker reads
     * and before the final policy, ownership, time and capacity checks. send must synchronously submit exactly one Cash(LimitOrder), without retries. */
    record Channel(BrokerAccount account, Object monitor, Function<LimitOrder, Decision> send,
                   Runnable prepare, Runnable release) implements AutoCloseable {
        public Channel(BrokerAccount account, Object monitor, Function<LimitOrder, Decision> send) {
            this(account, monitor, send, () -> {}, () -> {});
        }

        @Override public void close() { release.run(); }

        public Channel {
            Objects.requireNonNull(account);
            Objects.requireNonNull(monitor);
            Objects.requireNonNull(send);
            Objects.requireNonNull(prepare);
            Objects.requireNonNull(release);
        }
    }

    /** Initial broker response only. An ambiguous response must throw OutcomeUnknown. */
    sealed interface Decision {
        LimitOrder order();
    }

    record Accepted(LimitOrder order, String branch, String orderNumber) implements Decision {
        public Accepted {
            Objects.requireNonNull(order);
            if (!branch.matches("[0-9]{5}") || branch.equals("00000")
                    || !orderNumber.matches("[0-9]{10}") || orderNumber.equals("0000000000"))
                throw new IllegalArgumentException("Invalid broker reference");
        }
    }

    record Rejected(LimitOrder order, String messageCode) implements Decision {
        public Rejected {
            Objects.requireNonNull(order);
            if (messageCode.isBlank()) throw new IllegalArgumentException("Missing refusal code");
        }
    }
}
