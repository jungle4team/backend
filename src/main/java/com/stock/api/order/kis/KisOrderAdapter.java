package com.stock.api.order.kis;

import com.stock.api.order.kis.KisOrder.*;
import com.stock.api.order.kis.KisOrderTransport.*;
import com.stock.api.order.kis.KisReconciliation.Snapshot;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.Key;
import com.stock.api.order.port.OrderGateway.NotDispatched;
import com.stock.api.order.port.OrderGateway.OutcomeUnknown;
import com.stock.api.order.port.OrderGateway.Side;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongConsumer;

/** One in-memory instance per broker account. Acceptance is not a fill or confirmed cancellation. */
public final class KisOrderAdapter {
    public sealed interface Result {}
    public record Accepted(Reference reference) implements Result {}
    public record Rejected(String messageCode) implements Result {}
    /** F confirmed full rejection without supplying a REST message code. */
    public record ConfirmedRejection(Reference reference) implements Result {}
    public enum Unknown implements Result { INSTANCE }

    private record Attempt(KisOrder command, Result result) {}
    // Lower bounds, including quantities already reserved for accepted changes.
    private record Totals(long filled, long canceled) {
        static final Totals ZERO = new Totals(0, 0);

        static Totals from(Snapshot row) { return new Totals(row.filled(), row.canceled()); }

        boolean coveredBy(Snapshot row) {
            return row.filled() >= filled && row.canceled() >= canceled;
        }
    }

    private record BeforeChange(long remaining, Totals totals) {
        boolean supports(Snapshot parent, long required) {
            if (parent.remaining() > remaining - required) return false;
            if (required == 0) return true; // A confirmed full rejection transferred nothing.
            // A smaller remaining/available quantity alone cannot distinguish an outside cancel from a fill.
            return parent.quantity() - remaining - totals.filled() == totals.canceled()
                    && parent.canceled() - totals.canceled() >= required;
        }
    }
    private static final String PATH = "/uapi/domestic-stock/v1/trading/";
    private final BrokerAccount account;
    private final Clock clock;
    private final KisOrderTransport transport;
    private final Set<String> refusalCodes;
    private final Map<Key, Attempt> attempts = new HashMap<>();
    private final Map<Reference, Key> keys = new HashMap<>();
    private final Map<Reference, Key> pendingReferences = new HashMap<>();
    private final Map<Key, BeforeChange> unresolvedChanges = new HashMap<>();
    private final Map<Key, Lookup> lookups = new HashMap<>();
    private final Map<Key, Long> remainingCaps = new HashMap<>();
    private final Map<Key, Totals> accounted = new HashMap<>();
    private boolean submitting;

    public KisOrderAdapter(BrokerAccount account, Clock clock, KisOrderTransport transport,
                           Set<String> refusalCodes) {
        this.account = Objects.requireNonNull(account);
        this.clock = clock.withZone(ZoneId.of("Asia/Seoul"));
        this.transport = Objects.requireNonNull(transport);
        this.refusalCodes = Set.copyOf(refusalCodes);
        if (this.refusalCodes.stream().anyMatch(String::isBlank))
            throw new IllegalArgumentException("Empty refusal code");
    }

    /** Never infer a receipt from similar daily rows or resend the original command. */
    public synchronized Optional<Reference> acceptedCashReceipt(KisOrder command) {
        var attempt = attempts.get(command.key());
        if (!(command instanceof Cash) || attempt == null || !attempt.command().equals(command)
                || !(attempt.result() instanceof Accepted accepted)
                || !command.key().equals(keys.get(accepted.reference()))) return Optional.empty();
        return Optional.of(accepted.reference());
    }

    public synchronized Optional<Result> find(Key key) {
        return Optional.ofNullable(attempts.get(key)).map(Attempt::result);
    }

    public synchronized Optional<Key> findKey(Reference reference) {
        return Optional.ofNullable(keys.get(reference));
    }

    /** Opaque per-query token. A newer lookup supersedes older in-flight responses for this key. */
    public static final class Lookup {
        private final Key key;
        private final Reference reference;
        private KisReconciliation applied;

        private Lookup(Key key, Reference reference) {
            this.key = key;
            this.reference = reference;
        }
    }

    /** The server must independently verify the exact command-to-reference binding before lookup. */
    public synchronized Lookup beginReconciliation(KisOrder command, Reference reference) {
        Key key = command.key();
        Attempt attempt = attempts.get(key);
        if (submitting || attempt == null || attempt.result() != Unknown.INSTANCE)
            throw new IllegalStateException("No unresolved submission");
        Lookup previous = lookups.get(key);
        if (!command.equals(attempt.command()) || !account.equals(reference.account())
                || !command.tradingDay().equals(reference.tradingDay()) || keys.containsKey(reference)
                || (previous != null && !previous.reference.equals(reference))
                || (command instanceof Change change && parentReference(change).orderNumber().equals(reference.orderNumber())))
            throw new IllegalArgumentException("Conflicting order binding");
        Key owner = pendingReferences.putIfAbsent(reference, key);
        if (owner != null && !owner.equals(key)) throw new IllegalArgumentException("Reference under review");
        Lookup lookup = new Lookup(key, reference);
        lookups.put(key, lookup);
        return lookup;
    }

    /** No transport calls. Validate the whole pair before publishing any changes. */
    public synchronized Result reconcile(Lookup lookup, KisReconciliation evidence) {
        Key key = lookup.key;
        if (submitting || lookups.get(key) != lookup) throw new IllegalStateException("Stale lookup");
        Attempt attempt = attempts.get(key);
        if (lookup.applied != null) {
            if (!lookup.applied.equals(evidence)) throw new IllegalStateException("Conflicting lookup result");
            return attempt.result();
        }
        KisOrder command = attempt.command();
        Snapshot order = evidence.order();
        if (attempt.result() != Unknown.INSTANCE || keys.containsKey(lookup.reference))
            throw new IllegalStateException("Order already bound");
        checkSnapshot(command, lookup.reference, order);
        if (command instanceof Change change) {
            Snapshot parent = evidence.original().orElseThrow(() -> new IllegalArgumentException("Missing parent"));
            checkSnapshot(attempts.get(change.original()).command(), parentReference(change), parent);
            var before = unresolvedChanges.get(change.original());
            long required = order.denied() ? 0 : change.quantity();
            if (parent.denied() || !before.supports(parent, required)
                    || !accounted.get(change.original()).coveredBy(parent)
                    || parent.remaining() > remainingCaps.get(change.original())
                    || (change instanceof Cancel && order.canceled() != required))
                throw new IllegalArgumentException("Inconsistent change confirmation");
            // The confirmed parent already reflects the change. Never subtract it a second time.
            remainingCaps.put(change.original(), parent.remaining());
            accounted.put(change.original(), Totals.from(parent));
            unresolvedChanges.remove(change.original());
        } else if (evidence.original().isPresent()) {
            throw new IllegalArgumentException("Unexpected parent");
        }
        Result result = order.denied() ? new ConfirmedRejection(lookup.reference) : new Accepted(lookup.reference);
        pendingReferences.remove(lookup.reference);
        keys.put(lookup.reference, key);
        if (!order.denied() && !(command instanceof Cancel)) {
            remainingCaps.put(key, order.remaining());
            accounted.put(key, Totals.from(order));
        }
        attempts.put(key, new Attempt(command, result));
        lookup.applied = evidence;
        return result;
    }

    private Reference parentReference(Change change) {
        return ((Accepted) attempts.get(change.original()).result()).reference();
    }

    private void checkSnapshot(KisOrder command, Reference reference, Snapshot snapshot) {
        Optional<String> original = command instanceof Change change
                ? Optional.of(parentReference(change).orderNumber()) : Optional.empty();
        KisOrder root = command;
        while (root instanceof Change change) root = attempts.get(change.original()).command();
        Cash cash = (Cash) root;
        if (!snapshot.reference().equals(reference) || !snapshot.originalNumber().equals(original)
                || !cash.symbol().equals(snapshot.symbol()) || cash.side() != snapshot.side()
                || command.quantity() != snapshot.quantity())
            throw new IllegalArgumentException("Mismatched broker snapshot");
    }

    /** A full, matched daily row can establish the baseline for a future change, never a pending one. */
    public synchronized void limitRemaining(Key key, Snapshot confirmed) {
        if (submitting) throw new IllegalStateException("Submission in progress");
        Totals prior = accounted.get(key);
        if (prior == null || confirmed.denied() || !prior.coveredBy(confirmed))
            throw new IllegalArgumentException("Invalid confirmed totals");
        checkSnapshot(attempts.get(key).command(), confirmed.reference(), confirmed);
        limitRemaining(key, confirmed.reference(), confirmed.remaining());
        accounted.put(key, Totals.from(confirmed));
    }

    /** A remaining-only observation tightens the cap but does not prove how the reduction occurred. */
    public synchronized void limitRemaining(Key key, Reference reference, long remaining) {
        if (submitting) throw new IllegalStateException("Submission in progress");
        Long cap = remainingCaps.get(key);
        if (cap == null || !key.equals(keys.get(reference)) || remaining < 0 || remaining > cap)
            throw new IllegalArgumentException("Invalid confirmed remaining quantity or reference");
        remainingCaps.put(key, remaining);
    }

    public synchronized Result submit(KisOrder command) {
        // Java monitors are reentrant. A transport callback must not start another submission.
        if (submitting) throw new IllegalStateException("Reentrant submission");
        submitting = true;
        try {
            return submitOnce(command);
        } finally {
            submitting = false;
        }
    }

    /**
     * JDBC path. The caller holds a durable SUBMITTING claim and the parent reference
     * comes from that journal, so a process restart does not need the in-memory attempts map.
     * Run the final permission/age check after all broker reads, before the one POST.
     */
    public synchronized Result dispatchClaimed(KisOrder command, Reference original, long remaining,
                                                LongConsumer beforePost) {
        if (submitting || !account.equals(command.key().account()) || attempts.containsKey(command.key()))
            throw new IllegalStateException("Unusable submission key");
        submitting = true;
        try {
            requireToday(command);
            Request request;
            long possible = 0;
            if (command instanceof Cash cash && cash.price() == Market.INSTANCE && original == null) {
                request = cashRequest(account, cash);
            } else if (command instanceof Change change && original != null
                    && account.equals(original.account()) && original.tradingDay().equals(command.tradingDay())
                    && !unresolvedChanges.containsKey(change.original())) {
                possible = checkRemaining(change, original,
                        Math.min(remaining, remainingCaps.getOrDefault(change.original(), remaining)));
                request = changeRequest(original, change, possible);
            } else {
                throw new UnsupportedOrder("Invalid journal command");
            }
            beforePost.accept(possible);
            requireToday(command);
            Result result;
            try {
                result = decode(command.tradingDay(), transport.send(request));
            } catch (NotDispatched blocked) {
                throw blocked;
            } catch (RuntimeException failed) {
                throw new OutcomeUnknown(null);
            }
            if (result == Unknown.INSTANCE) throw new OutcomeUnknown(null);
            if (result instanceof Accepted(var ref) && ((original != null && ref.orderNumber().equals(original.orderNumber()))
                    || pendingReferences.containsKey(ref) || keys.containsKey(ref)))
                throw new OutcomeUnknown(null);
            return result;
        } finally {
            submitting = false;
        }
    }

    private Result submitOnce(KisOrder command) {
        Key key = command.key();
        if (!account.equals(key.account())) throw new UnsupportedOrder("Wrong broker account");
        Attempt previous = attempts.get(key);
        if (previous != null) {
            if (!command.equals(previous.command())) throw new IllegalArgumentException("clientOrderId conflict");
            if (previous.result() == Unknown.INSTANCE) throw new OutcomeUnknown(null);
            return previous.result();
        }
        requireToday(command);
        Request request = switch (command) {
            case Cash cash -> cashRequest(account, cash);
            case Change change -> prepare(change);
        };
        requireToday(command);
        attempts.put(key, new Attempt(command, Unknown.INSTANCE));
        if (command instanceof Change change) {
            Key parent = change.original();
            unresolvedChanges.put(parent, new BeforeChange(remainingCaps.get(parent), accounted.get(parent)));
        }

        Result result;
        try {
            result = decode(command.tradingDay(), transport.send(request));
        } catch (NotDispatched blocked) {
            attempts.put(key, new Attempt(command, new Rejected("BLOCKED")));
            if (command instanceof Change change) unresolvedChanges.remove(change.original());
            throw blocked;
        } catch (RuntimeException failure) {
            // Transport exceptions may contain credentials or raw response bodies.
            throw new OutcomeUnknown(null);
        }
        if (result == Unknown.INSTANCE) throw new OutcomeUnknown(null);
        if (result instanceof Accepted accepted) {
            if (command instanceof Change change
                    && parentReference(change).orderNumber().equals(accepted.reference().orderNumber()))
                throw new OutcomeUnknown(null);
            if (pendingReferences.containsKey(accepted.reference()) || keys.putIfAbsent(accepted.reference(), key) != null)
                throw new OutcomeUnknown(null);
            if (!(command instanceof Cancel)) {
                remainingCaps.put(key, command.quantity());
                accounted.put(key, Totals.ZERO);
            }
            if (command instanceof Change change) {
                remainingCaps.compute(change.original(), (id, cap) -> cap - change.quantity());
                accounted.compute(change.original(), (id, totals) ->
                        new Totals(totals.filled(), Math.addExact(totals.canceled(), change.quantity())));
            }
        }
        if (command instanceof Change change) unresolvedChanges.remove(change.original());
        attempts.put(key, new Attempt(command, result));
        return result;
    }

    private void requireToday(KisOrder command) {
        if (!command.tradingDay().equals(LocalDate.now(clock)))
            throw new IllegalArgumentException("Expected current KRX trading day");
    }

    private Request prepare(Change change) {
        if (change instanceof Cancel cancel && cancel.target() != null)
            throw new UnsupportedOrder("Receipt cancellation requires a durable claim");
        Key original = change.original();
        Attempt parent = attempts.get(original);
        if (parent == null || !(parent.result() instanceof Accepted(var reference))
                || parent.command().venue() != change.venue() || parent.command() instanceof Cancel || !reference.tradingDay().equals(change.tradingDay())
                || unresolvedChanges.containsKey(original))
            throw new IllegalStateException("Original order unavailable");
        long cap = remainingCaps.get(original);
        long possible = checkRemaining(change, reference, cap);
        remainingCaps.put(original, possible);
        return changeRequest(reference, change, possible);
    }

    private long checkRemaining(Change change, Reference reference, long cap) {
        if (change.quantity() > cap) throw new IllegalArgumentException("Exceeds remaining order");
        Available available = change instanceof Cancel cancel && cancel.target() != null
                ? transport.available(reference, cancel.target()) : transport.available(reference);
        if (available == null || !reference.equals(available.original())
                || available.possibleQuantity() < 0 || available.possibleQuantity() > cap)
            throw new IllegalStateException("Invalid psbl_qty");
        // An insufficient response also tightens the in-memory path's cap.
        if (remainingCaps.containsKey(change.original()))
            remainingCaps.merge(change.original(), available.possibleQuantity(), Math::min);
        if (change.quantity() > available.possibleQuantity())
            throw new IllegalStateException("Insufficient psbl_qty");
        return available.possibleQuantity();
    }

    static Request cashRequest(BrokerAccount account, Cash order) {
        boolean sell = order.side() == Side.SELL;
        return new Request(account, PATH + "order-cash", sell ? "TTTC0011U" : "TTTC0012U",
                Map.of("EXCG_ID_DVSN_CD", order.venue().name(), "PDNO", order.symbol(),
                        "ORD_DVSN", division(order.price()), "ORD_UNPR", price(order.price()),
                        "ORD_QTY", Long.toString(order.quantity()), "SLL_TYPE", sell ? "01" : "",
                        "CNDT_PRIC", ""));
    }

    static Request changeRequest(Reference original, Change change, long possible) {
        String action = "02";
        String division = "00";
        String price = "0";
        if (change instanceof Revise revision) {
            action = "01";
            division = division(revision.price());
            price = price(revision.price());
        }
        return new Request(original.account(), PATH + "order-rvsecncl", "TTTC0013U",
                Map.of("EXCG_ID_DVSN_CD", change instanceof Cancel cancel && cancel.target() != null
                                ? cancel.target().venue() : "KRX", "KRX_FWDG_ORD_ORGNO", original.branch(),
                        "ORGN_ODNO", original.orderNumber(), "RVSE_CNCL_DVSN_CD", action,
                        "ORD_DVSN", division, "ORD_UNPR", price,
                        "ORD_QTY", Long.toString(change.quantity()),
                        "QTY_ALL_ORD_YN", change.quantity() == possible ? "Y" : "N"));
    }

    private static String division(Price price) { return price instanceof Limit ? "00" : "01"; }
    private static String price(Price price) { return price instanceof Limit(long won) ? Long.toString(won) : "0"; }

    private Result decode(LocalDate day, Response response) {
        if (response == null) return Unknown.INSTANCE;
        boolean refusal = response.messageCode() != null && refusalCodes.contains(response.messageCode());
        if ("0".equals(response.resultCode()) && !refusal)
            return new Accepted(new Reference(account, day, response.branch(), response.orderNumber()));
        if ("1".equals(response.resultCode()) && refusal
                && response.branch() == null && response.orderNumber() == null)
            return new Rejected(response.messageCode());
        return Unknown.INSTANCE;
    }
}
