package com.stock.api.alert;

import com.stock.api.market.model.StockSymbol;
import com.stock.api.kis.ReplayMarketProvider;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.recovery.MarketRecovery.Connection;
import com.stock.api.market.recovery.MarketRecovery.Freshness;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.MarketSubscriptions.Lease;
import com.stock.api.market.stream.SubscriptionKey;
import com.stock.api.order.mock.InMemoryMockOrders;
import com.stock.api.order.port.OrderGateway.*;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalDate;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.market.stream.MarketDataProvider.KST;
import static com.stock.api.market.stream.MarketDataProvider.Source.REPLAY;
import static org.springframework.http.HttpStatus.*;

/** One server-owned user and replay room. Serialize edits with synchronous replay callbacks. */
public final class AlertRoom implements AutoCloseable {
    public enum Condition { AT_OR_ABOVE, AT_OR_BELOW, DROP_PERCENT }
    public enum Action { PAUSE, RESUME, CANCEL }
    public enum Status { ACTIVE, PAUSED, CANCELED, TRIGGERED, OPEN, FILLED, REJECTED }
    public enum Kind { PRICE, EXECUTION, REJECTION }
    public record Reservation(Side side, long limitPrice, long quantity) {}
    public record Rule(String symbol, Venue venue, Condition condition, Long targetPrice,
                       Long referencePrice, BigDecimal dropPercent, Reservation reservation) {
        public Rule {
            if (dropPercent != null) dropPercent = dropPercent.stripTrailingZeros();
        }

        void validate() {
            if (!StockSymbol.valid(symbol) || venue == null || condition == null)
                throw new ResponseStatusException(BAD_REQUEST);
            validatePrice();
            if (reservation != null && (venue != Venue.KRX || reservation.side() == null
                    || reservation.limitPrice() <= 0 || reservation.quantity() <= 0
                    || reservation.quantity() > Long.MAX_VALUE / reservation.limitPrice()))
                throw new ResponseStatusException(BAD_REQUEST);
        }

        void validatePrice() {
            if (condition == Condition.DROP_PERCENT) {
                if (targetPrice != null || referencePrice == null || referencePrice <= 0
                        || dropPercent == null || dropPercent.signum() <= 0 || dropPercent.scale() > 2
                        || dropPercent.compareTo(BigDecimal.valueOf(100)) >= 0)
                    throw new ResponseStatusException(BAD_REQUEST);
            } else if (targetPrice == null || targetPrice <= 0 || referencePrice != null || dropPercent != null) {
                throw new ResponseStatusException(BAD_REQUEST);
            }
        }

        boolean matches(long price) {
            return switch (condition) {
                case AT_OR_ABOVE -> price >= targetPrice;
                case AT_OR_BELOW -> price <= targetPrice;
                case DROP_PERCENT -> BigDecimal.valueOf(referencePrice - price).movePointRight(2)
                        .compareTo(BigDecimal.valueOf(referencePrice).multiply(dropPercent)) >= 0;
            };
        }
    }

    public record AlertView(UUID id, Rule rule, Status status, LocalDate tradingDay, Long latestPrice,
                       Instant quotedAt, boolean fresh) {}
    public record Notice(UUID id, Kind kind, String symbol, UUID alertId, UUID orderId, String executionId,
                         Long price, Long quantity, Rejection reason, Instant at, Instant readAt) {}

    private final long scope;
    private final ReplayMarketProvider feed;
    private final VirtualAccount account;
    private final InMemoryMockOrders orders;
    private final Predicate<Receipt> verified;
    private final MarketKey singleMarket;
    private final Duration maxAge;
    private final BooleanSupplier authorized;
    private final Map<UUID, Watch> watches = new LinkedHashMap<>();
    private final SequencedMap<UUID, Notice> inbox = new LinkedHashMap<>();
    private final Map<Key, Receipt> receipts = new HashMap<>();
    private JdbcAlertStore store;
    private boolean closed;

    public AlertRoom(long scope, ReplayMarketProvider feed, VirtualAccount account, InMemoryMockOrders orders,
                     Duration maxAge, BooleanSupplier authorized) {
        this(scope, feed, account, Objects.requireNonNull(orders), maxAge, authorized, null,
                receipt -> orders.find(receipt.order().key()).filter(receipt::equals).isPresent());
        orders.balance(account);
    }

    /** Single-owner local demo. The shared server owns matching and its order journal. */
    public static AlertRoom observe(long scope, ReplayMarketProvider feed, VirtualAccount account,
                                    Duration maxAge, MarketKey market, Predicate<Receipt> verified) {
        return observe(scope, feed, account, maxAge, market, verified, () -> true);
    }

    /** For user-bound observers, recheck authorization independently of the HTTP request. */
    public static AlertRoom observe(long scope, ReplayMarketProvider feed, VirtualAccount account,
                                    Duration maxAge, MarketKey market, Predicate<Receipt> verified,
                                    BooleanSupplier authorized) {
        if (!market.tradingDay().equals(LocalDate.ofInstant(feed.clock().instant(), KST)))
            throw new IllegalArgumentException("Wrong replay day");
        return new AlertRoom(scope, feed, account, null, maxAge, authorized, market, verified);
    }

    private AlertRoom(long scope, ReplayMarketProvider feed, VirtualAccount account, InMemoryMockOrders orders,
                      Duration maxAge, BooleanSupplier authorized, MarketKey singleMarket,
                      Predicate<Receipt> verified) {
        if (scope <= 0 || !maxAge.isPositive()) throw new IllegalArgumentException();
        this.scope = scope;
        this.feed = Objects.requireNonNull(feed);
        this.account = Objects.requireNonNull(account);
        this.orders = orders;
        this.singleMarket = singleMarket;
        this.verified = Objects.requireNonNull(verified);
        this.maxAge = maxAge;
        this.authorized = Objects.requireNonNull(authorized);
    }

    long scope() { return scope; }
    VirtualAccount account() { return account; }

    void restore(long userId, DataSource source, UUID roomId) {
        synchronized (feed) {
            check();
            if (store != null || !watches.isEmpty() || !receipts.isEmpty())
                throw new IllegalStateException("Expected a new alert room");
            // Observers use a new ephemeral execution account each run but the same tape and owner.
            String audience = singleMarket == null ? "MOCK:" + account.id()
                    : "OBSERVE:" + singleMarket.venue() + ":" + singleMarket.symbol();
            store = new JdbcAlertStore(source, userId, scope, roomId, audience,
                    LocalDate.ofInstant(feed.clock().instant(), KST));
            try {
                for (var saved : store.restore()) {
                    validate(saved.rule());
                    var watch = new Watch(saved.rule(), saved.id(), saved.orderId());
                    watches.put(watch.id, watch);
                    watch.status = saved.status();
                    if (watch.status == Status.ACTIVE) watch.start();
                    else if (watch.rule.reservation() != null &&
                            (watch.status == Status.TRIGGERED || watch.status == Status.OPEN)) {
                        // A lost response or engine restart does not authorize a second submit.
                        watch.status = Status.TRIGGERED;
                        orders.find(new Key(account, watch.orderId)).ifPresent(this::receipt);
                    }
                }
            } catch (RuntimeException failure) {
                close();
                throw failure;
            }
        }
    }

    private final class Watch {
        final UUID id;
        final UUID orderId;
        final Rule rule;
        final MarketKey market;
        Lease trade, book;
        Status status;
        MarketEvent.Trade latest;
        Instant bookAt, lastTradeAt;
        long bookGeneration;
        long volume = -1;

        Watch(Rule rule, UUID id, UUID orderId) {
            this.id = id;
            this.orderId = orderId;
            this.rule = rule;
            market = new MarketKey(rule.symbol(), rule.venue(), LocalDate.ofInstant(feed.clock().instant(), KST));
        }

        void start() {
            try {
                trade = feed.acquire(new SubscriptionKey(scope, market, Channel.TRADE, REPLAY));
                book = feed.acquire(new SubscriptionKey(scope, market, Channel.BOOK, REPLAY));
            } catch (IllegalStateException | IllegalArgumentException unavailable) {
                if (trade != null) trade.close();
                throw new ResponseStatusException(SERVICE_UNAVAILABLE);
            }
            status = Status.ACTIVE;
            latest = null;
            bookAt = null;
        }

        void stop(Status next) {
            status = next;
            if (trade != null) trade.close();
            if (book != null) book.close();
            trade = book = null;
        }

        boolean recent(Instant at, Instant received) {
            var now = feed.clock().instant();
            return at != null && !at.isAfter(received) && !received.isAfter(now)
                    && Duration.between(at, now).compareTo(maxAge) < 0;
        }

        Instant quotedAt() {
            return latest == null ? null : market.tradingDay().atTime(latest.tick().time()).atZone(KST).toInstant();
        }

        boolean ready() {
            if (status != Status.ACTIVE || latest == null || bookAt == null) return false;
            long gen = latest.generation();
            return bookGeneration == gen && trade.isCurrent(gen) && book.isCurrent(gen)
                    && trade.canEvaluate(gen) && book.canEvaluate(gen)
                    && recent(quotedAt(), latest.receivedAt()) && recent(bookAt, feed.clock().instant());
        }

        AlertView view() {
            return new AlertView(id, rule, status, market.tradingDay(),
                    latest == null ? null : latest.tick().price(), quotedAt(), ready());
        }

        void accept(MarketEvent event) {
            if (!market.equals(event.key().market()) || (status != Status.ACTIVE && status != Status.OPEN)) return;
            if (event instanceof MarketEvent.Book b) {
                if (!book.isCurrent(b.generation())) return;
                var at = market.tradingDay().atTime(b.book().time()).atZone(KST).toInstant();
                bookGeneration = b.generation();
                bookAt = recent(at, b.receivedAt()) && b.book().phase() == MarketPhase.REGULAR
                        && b.status().freshness() == Freshness.FRESH && b.status().connection() == Connection.CONNECTED
                        ? at : null;
                return;
            }
            if (status != Status.ACTIVE || !(event instanceof MarketEvent.Trade t)
                    || !trade.isCurrent(t.generation()) || t.tick().cumulativeVolume() <= volume) return;
            volume = t.tick().cumulativeVolume();
            latest = null;
            if (!t.status().canEvaluate() || t.status().freshness() != Freshness.FRESH
                    || t.status().connection() != Connection.CONNECTED || t.status().phase() != MarketPhase.REGULAR
                    || t.tick().phase() != MarketPhase.REGULAR || t.tick().price() <= 0) return;
            var at = market.tradingDay().atTime(t.tick().time()).atZone(KST).toInstant();
            if (lastTradeAt != null && at.isBefore(lastTradeAt)) return;
            lastTradeAt = at;
            latest = t;
            if (!ready()) {
                latest = null;
                return;
            }
            long price = t.tick().price();
            if (!rule.matches(price)) return;
            var plan = rule.reservation();
            var notice = new Notice(UUID.randomUUID(), Kind.PRICE, rule.symbol(), id, null, null,
                    price, null, null, quotedAt(), null);
            if (store != null && !store.claim(notice)) {
                // A different process already changed or claimed this rule. Never submit from stale state.
                stop(Status.TRIGGERED);
                return;
            }
            status = Status.TRIGGERED;
            if (store == null) add(notice);
            if (plan == null) {
                stop(Status.TRIGGERED);
                return;
            }
            // Consume before submitting. The same rule can never re-arm or get another order key.
            receipt(orders.submit(limitOrder()));
        }

        LimitOrder limitOrder() {
            var plan = rule.reservation();
            return new LimitOrder(new Key(account, orderId), rule.symbol(), market.tradingDay(),
                    plan.side(), plan.limitPrice(), plan.quantity());
        }
    }

    private void check() {
        if (closed || !authorized.getAsBoolean()) {
            close();
            throw new ResponseStatusException(FORBIDDEN);
        }
    }

    private void validate(Rule rule) {
        rule.validate();
        if (singleMarket != null && (rule.reservation() != null || !singleMarket.symbol().equals(rule.symbol())
                || singleMarket.venue() != rule.venue())) throw new ResponseStatusException(BAD_REQUEST);
    }

    public AlertView save(Rule rule) {
        synchronized (feed) {
            check();
            validate(rule);
            for (var w : watches.values()) {
                if (w.rule.equals(rule) && (w.status == Status.ACTIVE || w.status == Status.PAUSED
                        || w.status == Status.OPEN || (w.status == Status.TRIGGERED && rule.reservation() != null)))
                    throw new ResponseStatusException(CONFLICT);
            }
            var watch = new Watch(rule, UUID.randomUUID(), UUID.randomUUID());
            watch.start();
            try {
                if (store != null) store.save(watch.id, watch.orderId, rule);
            } catch (RuntimeException failure) {
                watch.stop(Status.CANCELED);
                throw failure;
            }
            watches.put(watch.id, watch);
            return watch.view();
        }
    }

    public List<AlertView> list() {
        synchronized (feed) {
            check();
            return watches.values().stream().map(Watch::view).toList();
        }
    }

    public AlertView change(UUID id, Action action) {
        synchronized (feed) {
            check();
            var watch = watches.get(id);
            if (watch == null) throw new ResponseStatusException(NOT_FOUND);
            if (action == Action.RESUME && watch.status == Status.PAUSED) {
                watch.start();
                try {
                    if (store != null) store.change(id, Status.PAUSED, Status.ACTIVE);
                } catch (RuntimeException failure) {
                    watch.stop(Status.PAUSED);
                    throw failure;
                }
            } else if ((action == Action.PAUSE && watch.status == Status.ACTIVE)
                    || (action == Action.CANCEL && (watch.status == Status.ACTIVE || watch.status == Status.PAUSED))) {
                var next = action == Action.PAUSE ? Status.PAUSED : Status.CANCELED;
                if (store != null) store.change(id, watch.status, next);
                watch.stop(next);
            } else throw new ResponseStatusException(CONFLICT);
            return watch.view();
        }
    }

    /** Connect to this replay room's synchronous publisher. Never accept events from the browser. */
    public void onMarket(MarketEvent event) {
        // ReplayMarketProvider publishes synchronously under its own monitor. A numeric scope may
        // be reused after unbind, so never accept delayed callbacks from a previous provider.
        if (event.source() != REPLAY || event.key().accountId() != scope || !Thread.holdsLock(feed)) return;
        synchronized (feed) {
            if (closed) return;
            if (!authorized.getAsBoolean()) { close(); return; }
            watches.values().forEach(w -> w.accept(event));
            // One depth update per account, even when several reservations are open.
            if (orders != null && event instanceof MarketEvent.Book book) {
                for (var watch : watches.values()) {
                    if (watch.status == Status.OPEN && watch.market.equals(book.key().market())
                            && watch.bookAt != null && watch.bookGeneration == book.generation()) {
                        orders.onBook(account, watch.book, book).forEach(this::receipt);
                        break;
                    }
                }
            }
        }
    }

    /** Accept authoritative virtual receipts only, including manually placed virtual orders. */
    public void receipt(Receipt result) {
        var key = result.order().key();
        if (!account.equals(key.account())) return;
        synchronized (feed) {
            if (closed) return;
            if (!authorized.getAsBoolean()) { close(); return; }
            if (!LocalDate.ofInstant(feed.clock().instant(), KST).equals(result.order().tradingDay())) return;
            if (singleMarket != null && (!singleMarket.symbol().equals(result.order().symbol())
                    || !singleMarket.tradingDay().equals(result.order().tradingDay())
                    || singleMarket.venue() != Venue.KRX)) return;
            if (!verified.test(result)) return;
            var old = receipts.get(key);
            if (old != null && !result.advances(old)) return;
            var watch = watches.values().stream().filter(w -> w.orderId.equals(key.clientOrderId()))
                    .findFirst().orElse(null);
            if (watch != null && (watch.rule.reservation() == null || !watch.limitOrder().equals(result.order())
                    || (watch.status != Status.TRIGGERED && watch.status != Status.OPEN))) return;
            var next = switch (result.state()) {
                case OPEN, PARTIALLY_FILLED -> Status.OPEN;
                case FILLED -> Status.FILLED;
                case CANCELED -> Status.CANCELED;
                case REJECTED -> Status.REJECTED;
                default -> throw new IllegalStateException();
            };
            var symbol = result.order().symbol();
            var events = new ArrayList<Notice>();
            if (result.state() == State.REJECTED)
                events.add(new Notice(UUID.randomUUID(), Kind.REJECTION, symbol, null, key.clientOrderId(), null,
                        null, null, result.rejection().orElseThrow(), result.receivedAt(), null));
            for (var e : result.executions().subList(old == null ? 0 : old.executions().size(), result.executions().size()))
                events.add(new Notice(UUID.randomUUID(), Kind.EXECUTION, symbol, null, key.clientOrderId(), e.executionId(),
                        e.fill().price(), e.fill().quantity(), null, e.fill().tradedAt(), null));
            if (store != null) store.receipt(watch == null ? null : watch.id, next, events);
            else events.forEach(this::add);
            if (watch != null) {
                if (next == Status.OPEN) {
                    if (watch.book == null) watch.start();
                    watch.status = Status.OPEN;
                } else watch.stop(next);
            }
            receipts.put(key, result);
        }
    }

    private void add(Notice notice) { inbox.put(notice.id(), notice); }

    public List<Notice> inbox() {
        synchronized (feed) {
            check();
            return store == null ? List.copyOf(inbox.sequencedValues().reversed()) : store.inbox();
        }
    }

    public Notice markRead(UUID id) {
        return markRead(id, InstantSource.system());
    }

    // Playback may restart or run ahead of the server. Keep the first read at or after the recorded event.
    Notice markRead(UUID id, InstantSource serverClock) {
        synchronized (feed) {
            check();
            if (store != null) return store.read(id, serverClock.instant());
            var n = inbox.get(id);
            if (n == null) throw new ResponseStatusException(NOT_FOUND);
            if (n.readAt() != null) return n;
            var now = serverClock.instant();
            var read = new Notice(id, n.kind(), n.symbol(), n.alertId(), n.orderId(), n.executionId(),
                    n.price(), n.quantity(), n.reason(), n.at(), now.isBefore(n.at()) ? n.at() : now);
            add(read);
            return read;
        }
    }

    @Override public void close() {
        synchronized (feed) {
            if (closed) return;
            closed = true;
            for (var w : watches.values()) w.stop(Status.CANCELED);
        }
    }
}
