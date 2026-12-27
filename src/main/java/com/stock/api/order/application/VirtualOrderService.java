package com.stock.api.order.application;

import com.stock.api.order.application.OrderDraft.Terms;
import com.stock.api.order.application.OrderJournal.Entry;
import com.stock.api.order.port.OrderGateway;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader;
import java.time.*;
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
        return journal.create(draft);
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
        if (!confirmed || !draft.order().equals(reviewed.forAccount(owner.account(), draft.order().tradingDay())))
            throw new IllegalStateException("Order was not confirmed");
        if (current.state() != State.DRAFT) return current;
        var order = draft.confirm(owner.userId(), owner.account(), reviewed, true, day(), wall.instant());
        var balance = balances.balance(owner.account());
        if (!balance.account().equals(owner.account())) throw new SecurityException("Wrong balance");
        long available = order.side() == Side.BUY ? balance.availableCash() / order.limitPrice()
                : balance.position(order.symbol()).sellableQuantity();
        if (order.quantity() > available) {
            var latest = owned(id, owner);
            if (latest.state() != State.DRAFT) return latest;
            throw new IllegalStateException("Insufficient capacity");
        }
        access.requireTradable(owner, order);
        if (!access.requireOwner().equals(owner) || !order.tradingDay().equals(day()))
            throw new SecurityException("Session changed");
        if (!journal.claim(id, wall.instant())) {
            var latest = owned(id, owner);
            if (latest.state() == State.DRAFT) throw new IllegalStateException("Draft expired");
            return latest;
        }
        try {
            return journal.record(id, gateway.submit(order));
        } catch (OutcomeUnknown lost) {
            journal.unknown(id);
            return owned(id, owner);
        }
    }

    public Entry find(UUID id) {
        var owner = access.requireOwner();
        var current = owned(id, owner);
        return switch (current.state()) {
            case SUBMITTING, UNKNOWN, OPEN, PARTIALLY_FILLED -> gateway.find(current.draft().order().key())
                    .map(result -> journal.record(id, result)).orElse(current);
            default -> current;
        };
    }

    public Entry cancel(UUID id) {
        var owner = access.requireOwner();
        var current = owned(id, owner);
        if (current.state() == State.CANCELED || current.cancelPending()) return current;
        if (current.state() != State.OPEN && current.state() != State.PARTIALLY_FILLED)
            throw new IllegalStateException("Not cancellable");
        if (!journal.beginCancel(id)) return owned(id, owner);
        try {
            return journal.record(id, gateway.cancel(current.draft().order().key()));
        } catch (OutcomeUnknown lost) {
            return owned(id, owner);
        } catch (IllegalStateException closed) {
            // A fill could have won the race. Read the authoritative state before reporting a conflict.
            return find(id);
        }
    }
}
