package com.stock.api.order.application;

import com.stock.api.order.application.OrderDraft.Terms;
import com.stock.api.order.application.OrderJournal.Entry;
import com.stock.api.order.application.OrderJournal.CheckFailure;
import com.stock.api.order.port.OrderGateway;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader;
import java.time.*;
import java.util.Optional;
import java.util.UUID;
import static com.stock.api.market.stream.MarketDataProvider.KST;

/** Bound to a server-selected virtual trading session. No transport retry or broker routing here. */
public final class VirtualOrderService {
    public interface Access {
        /** Called for every action. Reject expired sessions or revoked ownership. */
        Owner requireOwner();
        /** Validate the current KRX market, price and account limits immediately before dispatch. */
        void requireTradable(Owner owner, LimitOrder order);
    }

    public record Owner(long userId, VirtualAccount account) {
        public Owner {
            if (userId <= 0 || account == null) throw new SecurityException("Inactive session");
        }
    }

    private final Access access;
    private final Clock wall, market;
    private final OrderJournal journal;
    private final OrderGateway gateway;
    private final VirtualBalanceReader balances;

    public VirtualOrderService(Access access, Clock wall, Clock market, OrderJournal journal,
                               OrderGateway gateway, VirtualBalanceReader balances) {
        this.access = access;
        this.wall = wall;
        this.market = market;
        this.journal = journal;
        this.gateway = gateway;
        this.balances = balances;
    }

    private LocalDate day() { return LocalDate.ofInstant(market.instant(), KST); }

    public Entry draft(Terms terms) {
        var owner = access.requireOwner();
        var draft = OrderDraft.create(owner.userId(), owner.account(), terms, day(), wall.instant());
        var existing = journal.existing(draft.order().key());
        if (existing.isPresent()) {
            var saved = existing.get().draft();
            saved.checkOwner(owner.userId(), owner.account());
            if (!saved.order().equals(draft.order())) {
                journal.checkFailed(saved.id(), CheckFailure.KEY_CONFLICT);
                throw new IllegalStateException("clientOrderId conflict");
            }
            return existing.get();
        }
        return journal.create(draft.preview(balances.balance(owner.account())));
    }

    private Entry owned(UUID id, Owner owner) {
        var current = journal.get(id);
        current.draft().checkOwner(owner.userId(), owner.account());
        return current;
    }

    public Entry submit(UUID id, Terms reviewed, boolean confirmed) {
        var owner = access.requireOwner();
        var current = owned(id, owner);
        var draft = current.draft();
        var order = draft.order();
        try {
            Terms.validate(reviewed);
        } catch (IllegalArgumentException invalid) {
            journal.checkFailed(id, CheckFailure.INVALID_TERMS);
            throw invalid;
        }
        if (!confirmed || !order.equals(reviewed.forAccount(owner.account(), order.tradingDay()))) {
            journal.checkFailed(id, CheckFailure.CONFIRMATION);
            throw new IllegalStateException("Order was not confirmed");
        }
        if (current.state() != State.DRAFT) return duplicate(current);

        CheckFailure check = CheckFailure.TRADING_DAY;
        try {
            var today = day();
            if (order.tradingDay().equals(today)) check = CheckFailure.EXPIRED;
            draft.confirm(owner.userId(), owner.account(), reviewed, true, today, wall.instant());
            check = CheckFailure.BALANCE;
            var balance = balances.balance(owner.account());
            if (!balance.account().equals(owner.account())) throw new SecurityException("Wrong balance");
            boolean buy = order.side() == Side.BUY;
            long available = buy ? balance.availableCash() / order.limitPrice()
                    : balance.position(order.symbol()).sellableQuantity();
            if (order.quantity() > available) {
                check = buy ? CheckFailure.INSUFFICIENT_CASH : CheckFailure.INSUFFICIENT_QUANTITY;
                throw new IllegalStateException("Insufficient capacity");
            }
            check = CheckFailure.TRADABILITY;
            access.requireTradable(owner, order);
            check = CheckFailure.SESSION;
            requireSameOwner(owner);
            check = CheckFailure.TRADING_DAY;
            if (!order.tradingDay().equals(day())) throw new SecurityException("Trading day changed");
        } catch (RuntimeException failure) {
            // Another request may have claimed this draft while we were checking the balance or market.
            if (!(failure instanceof SecurityException) && check != CheckFailure.SESSION) {
                var latest = owned(id, owner);
                if (latest.state() != State.DRAFT) {
                    try {
                        requireSameOwner(owner);
                    } catch (RuntimeException sessionFailure) {
                        journal.checkFailed(id, CheckFailure.SESSION);
                        throw sessionFailure;
                    }
                    return duplicate(latest);
                }
            }
            journal.checkFailed(id, check);
            throw failure;
        }
        if (!journal.claim(id, wall.instant())) {
            var latest = owned(id, owner);
            if (latest.state() != State.DRAFT) return duplicate(latest);
            journal.checkFailed(id, CheckFailure.EXPIRED);
            throw new IllegalStateException("Draft expired");
        }
        try {
            return journal.record(id, gateway.submit(order));
        } catch (OutcomeUnknown lost) {
            journal.unknown(id);
            return owned(id, owner);
        }
    }

    private void requireSameOwner(Owner owner) {
        if (!owner.equals(access.requireOwner())) throw new SecurityException("Session changed");
    }

    private Entry duplicate(Entry current) {
        journal.checkFailed(current.draft().id(), CheckFailure.DUPLICATE_CLAIM);
        return current;
    }

    public Entry find(UUID id) {
        var owner = access.requireOwner();
        var current = owned(id, owner);
        return switch (current.state()) {
            case SUBMITTING, UNKNOWN, OPEN, PARTIALLY_FILLED -> {
                Optional<Long> attempt = current.cancelPending() ? journal.recoverableCancel(id) : Optional.empty();
                yield gateway.find(current.draft().order().key())
                        .map(result -> journal.record(id, result, attempt)).orElse(current);
            }
            default -> current;
        };
    }

    public Entry cancel(UUID id) {
        var owner = access.requireOwner();
        var current = owned(id, owner);
        if (current.state() == State.CANCELED) return current;
        if (current.cancelPending()) return find(id);
        if (current.state() != State.OPEN && current.state() != State.PARTIALLY_FILLED)
            throw new IllegalStateException("Not cancellable");
        var attempt = journal.beginCancel(id);
        if (attempt.isEmpty()) return owned(id, owner);
        try {
            return journal.record(id, gateway.cancel(current.draft().order().key()));
        } catch (OutcomeUnknown lost) {
            journal.cancelUnknown(id, attempt.get());
            return owned(id, owner);
        } catch (IllegalStateException closed) {
            // A fill could have won the race. Read the authoritative state before reporting a conflict.
            return find(id);
        }
    }
}
