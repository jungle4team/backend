package com.stock.api.order.port;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Application port for domestic limit orders. Bind one adapter on the server.
 * Account references are resolved after authorization, never from a client routing flag.
 * Adapters must reject unsupported account types before I/O and must never switch destinations.
 */
public interface OrderGateway {
    enum Side { BUY, SELL }
    /** The first three states are local to the submitting application. UNKNOWN requires lookup. */
    enum State {
        DRAFT, SUBMITTING, UNKNOWN, OPEN, PARTIALLY_FILLED, FILLED, CANCELED, REJECTED;

        public boolean canTransitionTo(State next) {
            Objects.requireNonNull(next);
            return switch (this) {
                case DRAFT -> next == SUBMITTING;
                case SUBMITTING -> next == UNKNOWN || next.confirmed();
                case UNKNOWN -> next.confirmed();
                case OPEN, PARTIALLY_FILLED -> next == PARTIALLY_FILLED || next == FILLED || next == CANCELED;
                case FILLED, CANCELED, REJECTED -> false;
            };
        }

        public boolean confirmed() {
            return this != DRAFT && this != SUBMITTING && this != UNKNOWN;
        }
    }

    enum Rejection { INSUFFICIENT_CASH, INSUFFICIENT_QUANTITY, MARKET_CLOSED, INVALID_ORDER }

    /** Positive evidence that the request never reached the HTTP client. Never infer this from a timeout. */
    final class NotDispatched extends IllegalStateException {
        public NotDispatched() { super("Order blocked before dispatch"); }
    }

    /** Reconcile by key. Never retry submit or release a reservation on a transport timeout. */
    final class OutcomeUnknown extends RuntimeException {
        public OutcomeUnknown(Throwable cause) { super("Order outcome unknown", cause); }
    }

    sealed interface AccountRef permits VirtualAccount, BrokerAccount {}

    record VirtualAccount(UUID id) implements AccountRef {
        public VirtualAccount { Objects.requireNonNull(id); }
    }

    /** Local broker_accounts.id only. Neither an account number nor a credential. */
    record BrokerAccount(long id) implements AccountRef {
        public BrokerAccount {
            if (id <= 0) throw new IllegalArgumentException("Invalid broker account reference");
        }
    }

    record Key(AccountRef account, UUID clientOrderId) {
        public Key {
            Objects.requireNonNull(account);
            Objects.requireNonNull(clientOrderId);
        }
    }

    record LimitOrder(Key key, String symbol, LocalDate tradingDay, Side side, long limitPrice, long quantity, Venue venue) {
        public LimitOrder(Key key, String symbol, LocalDate tradingDay, Side side, long limitPrice, long quantity) {
            this(key, symbol, tradingDay, side, limitPrice, quantity, Venue.KRX);
        }

        public LimitOrder {
            if (venue != Venue.KRX && (venue != Venue.NXT || !(key.account() instanceof BrokerAccount)))
                throw new IllegalArgumentException("Unsupported limit venue");
            Objects.requireNonNull(key);
            Objects.requireNonNull(tradingDay);
            Objects.requireNonNull(side);
            if (!StockSymbol.valid(symbol) || limitPrice <= 0 || quantity <= 0)
                throw new IllegalArgumentException("Invalid limit order");
        }
    }

    record Fill(long price, long quantity, Instant tradedAt) {
        public Fill {
            Objects.requireNonNull(tradedAt);
            if (price <= 0 || quantity <= 0) throw new IllegalArgumentException("Invalid fill");
        }
    }

    /** ID is stable on every lookup and unique within the order key. */
    record Execution(String executionId, Fill fill) {
        public Execution {
            if (executionId.isBlank()) throw new IllegalArgumentException("Missing execution ID");
            Objects.requireNonNull(fill);
        }
    }

    /** Authoritative snapshot. receivedAt is the gateway's initial decision time, even for rejections. */
    record Receipt(LimitOrder order, Instant receivedAt, State state, List<Execution> executions,
                   Optional<Rejection> rejection) {
        public Receipt {
            Objects.requireNonNull(receivedAt);
            executions = List.copyOf(executions);
            if (!state.confirmed() || (state == State.REJECTED) != rejection.isPresent())
                throw new IllegalArgumentException("Invalid gateway state or rejection");
            long remaining = order.quantity();
            var ids = new HashSet<String>();
            for (var execution : executions) {
                var fill = execution.fill();
                boolean outsideLimit = order.side() == Side.BUY
                        ? fill.price() > order.limitPrice() : fill.price() < order.limitPrice();
                if (!ids.add(execution.executionId()) || fill.quantity() > remaining
                        || fill.tradedAt().isBefore(receivedAt) || outsideLimit)
                    throw new IllegalArgumentException("Invalid execution");
                remaining -= fill.quantity();
            }
            boolean valid = switch (state) {
                case OPEN, REJECTED -> executions.isEmpty();
                case PARTIALLY_FILLED -> remaining > 0 && !executions.isEmpty();
                case FILLED -> remaining == 0;
                case CANCELED -> remaining > 0;
                default -> false;
            };
            if (!valid) throw new IllegalArgumentException("Inconsistent execution total");
        }

        public long filledQuantity() {
            return executions.stream().mapToLong(e -> e.fill().quantity()).sum();
        }

        /** Only the quantity still executable. Canceled and rejected orders have none. */
        public long remainingQuantity() {
            return state == State.OPEN || state == State.PARTIALLY_FILLED
                    ? order.quantity() - filledQuantity() : 0;
        }

        /** Ignore identical or older snapshots. Never replace history or roll back a terminal state. */
        public boolean advances(Receipt previous) {
            if (!order.equals(previous.order) || !receivedAt.equals(previous.receivedAt))
                throw new IllegalArgumentException("Different order or initial decision");
            int common = Math.min(previous.executions.size(), executions.size());
            if (!executions.subList(0, common).equals(previous.executions.subList(0, common)))
                throw new IllegalArgumentException("Conflicting execution history");
            return previous.state.canTransitionTo(state) && executions.size() >= previous.executions.size()
                    && (previous.state != state || executions.size() > common);
        }
    }

    /** Same key and payload return the existing receipt. A different payload is a conflict.
     * Reconcile an ambiguous outcome via find, never by automatically submitting again. */
    Receipt submit(LimitOrder order);

    /** Resolve the application key to the adapter's order reference. Absence does not authorize a retry. */
    Optional<Receipt> find(Key key);

    Receipt cancel(Key key);
}
