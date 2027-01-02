package com.stock.api.market.kiwoom;

import com.stock.api.auth.AccountMarketHandshake.Member;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.quote.MarketQuoteSource;
import com.stock.api.market.quote.QuoteClientProvider;
import com.stock.api.market.quote.QuoteController.*;
import com.stock.api.auth.AccountSession;
import com.stock.api.market.stream.*;
import com.stock.api.order.guard.OrderBlock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import com.stock.api.market.web.MarketAccess;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.market.stream.MarketDataProvider.KST;

/** Adapter boundary only. An absent bridge never falls back to KIS or replay. */
final class KiwoomMarket implements MarketQuoteSource, MarketAccess, MarketFeedHealth, LiveMarketHealth, StreamingOrderSource {
    private final Set<Tab> tabs = ConcurrentHashMap.newKeySet();
    private final Optional<KiwoomCollector> collector;
    private final boolean enabled;
    private final Clock clock;
    private final long timeoutMs;

    KiwoomMarket(Optional<KiwoomCollector> collector, boolean enabled, Clock clock, long timeoutMs) {
        if (timeoutMs <= 0 || timeoutMs > 60000) throw new IllegalArgumentException("Invalid collector timeout");
        this.collector = collector;
        this.enabled = enabled;
        this.clock = clock.withZone(KST);
        this.timeoutMs = timeoutMs;
    }

    private record Feed(KiwoomCollector.Status status, Snapshot health) {
        Feed(State state) { this(null, new Snapshot(state)); }
        boolean current(long id) { return health.available() && status.feedId() == id; }
    }

    private boolean recent(Instant at, Instant now) {
        return at != null && !at.isAfter(now) && at.isAfter(now.minusMillis(timeoutMs));
    }

    private Feed feed() {
        if (!enabled) return new Feed(State.DISABLED);
        if (collector.isEmpty()) return new Feed(State.NOT_CONFIGURED);
        KiwoomCollector.Status s;
        try {
            s = collector.get().status();
        } catch (RuntimeException unavailable) {
            return new Feed(State.DISCONNECTED);
        }
        if (s == null || s.phase() == null || s.phase() == KiwoomCollector.Phase.DISCONNECTED)
            return new Feed(State.DISCONNECTED);
        var now = clock.instant();
        State state;
        if (s.feedId() <= 0 || !now.atZone(KST).toLocalDate().equals(s.tradingDay()) || !recent(s.heartbeatAt(), now))
            state = State.STALE;
        else if (s.phase() == KiwoomCollector.Phase.RECOVERING) state = State.RECOVERING;
        else if (s.phase() == KiwoomCollector.Phase.IDLE) state = State.IDLE;
        else state = recent(s.lastTradeAt(), now) && recent(s.lastBookAt(), now) ? State.READY : State.STALE;
        return new Feed(s, new Snapshot(state, s.lastTradeAt(), s.lastBookAt()));
    }

    @Override public Snapshot snapshot() { return feed().health(); }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
    }

    private long currentId() {
        var feed = feed();
        if (!feed.health().available()) throw unavailable();
        return feed.status().feedId();
    }

    @Override public QuoteClientProvider.Client bind(String symbol, Venue venue, Clock requestClock) {
        if (venue != Venue.KRX || !StockSymbol.valid(symbol)) throw unavailable();
        var snapshot = feed();
        if (!snapshot.health().available()) {
            // Disconnected sessions can read stored candles only, never a stale price or order signal.
            if (!enabled || !(collector.orElse(null) instanceof KiwoomBridge bridge)) throw unavailable();
            return new QuoteClientProvider.Client() {
                @Override public Price price() { throw unavailable(); }
                @Override public History history(Period period, Basis basis, LocalDate from, LocalDate to) {
                    return bridge.history(symbol,period,basis,from,to,requestClock);
                }
            };
        }
        long id = snapshot.status().feedId();
        var client = collector.orElseThrow().krx(id, symbol, requestClock);
        if (client == null) throw unavailable();
        return new QuoteClientProvider.Client() {
            private void verify(String actual, Venue source) {
                if (!symbol.equals(actual) || source != Venue.KRX || !feed().current(id)) throw unavailable();
            }

            @Override public Price price() {
                var value = client.price();
                if (value != null) verify(value.symbol(), value.venue());
                return value;
            }

            @Override public QuoteClientProvider.ScreeningQuote screeningQuote() {
                var value = client.screeningQuote();
                if (value == null) {
                    if (!feed().current(id)) throw unavailable();
                    return null;
                }
                var price = value.price();
                if (price == null || price.basis() != Basis.ORIGINAL || !snapshot.status().tradingDay().equals(price.tradingDay())
                        || value.asOf() == null || !price.tradingDay().equals(value.asOf().atZone(KST).toLocalDate())
                        || price.fetchedAt() == null || value.asOf().isAfter(price.fetchedAt().toInstant())
                        || !recent(value.asOf(),clock.instant()) || !recent(price.fetchedAt().toInstant(),clock.instant()))
                    throw unavailable();
                verify(price.symbol(),price.venue());
                return value;
            }

            @Override public Session session() {
                var value = client.session();
                if (value != null) verify(value.symbol(), value.venue());
                return value;
            }

            @Override public ViStatus viStatus() {
                var value = client.viStatus();
                if (value != null) verify(value.symbol(), value.venue());
                return value;
            }

            @Override public InvestorFlow investorFlow() {
                var value = client.investorFlow();
                if (value != null) verify(value.symbol(), value.venue());
                return value;
            }

            @Override public MarketCalendar calendar() {
                return krxCalendar(requestClock);
            }

            @Override public History history(Period period, Basis basis, LocalDate from, LocalDate to) {
                var value = client.history(period, basis, from, to);
                if (value != null) {
                    verify(value.symbol(), value.venue());
                    if (value.period() != period || value.basis() != basis
                            || !from.equals(value.from()) || !to.equals(value.to())) throw unavailable();
                }
                return value;
            }
        };
    }

    @Override public MarketCalendar krxCalendar(Clock requestClock) {
        // Day evidence survives the OCX closing before the balance job or a Spring restart.
        if (enabled && collector.orElse(null) instanceof KiwoomBridge bridge && bridge.real())
            return bridge.confirmedDay(requestClock);
        long id = currentId();
        var value = collector.orElseThrow().calendar(id, requestClock);
        if (value == null || value.venue() != Venue.KRX || !feed().current(id)
                || !LocalDate.now(requestClock.withZone(KST)).equals(value.date())) throw unavailable();
        return value;
    }

    @Override public Optional<Scope> authorize(Principal principal) {
        if (!(principal instanceof Member member) || !member.valid()) return Optional.empty();
        var feed = feed();
        if (!feed.health().available()) return Optional.empty();
        long id = feed.status().feedId();
        var day = feed.status().tradingDay();
        var bridge = collector.orElseThrow();
        BooleanSupplier valid = () -> member.valid() && feed().current(id);
        return Optional.of(new Scope(id, MarketDataProvider.Source.LIVE, day, clock, timeoutMs,
                key -> {
                    check(key, day, valid);
                    var chart = bridge.openChart(id, key);
                    if (!valid.getAsBoolean()) {
                        chart.close();
                        throw unavailable();
                    }
                    if (!(bridge instanceof KiwoomBridge receiver) || !receiver.real()) return chart;
                    var tab = new Tab(member,key,id,chart);
                    tabs.add(tab);
                    return tab;
                }, (key, before, limit) -> {
                    check(key, day, valid);
                    var rows = bridge.minutes(id).before(key, before, limit);
                    if (!valid.getAsBoolean() || rows.stream().anyMatch(row -> !key.equals(row.market())))
                        throw unavailable();
                    return rows;
                }, valid, Set.of(Venue.KRX)));
    }

    private final class Tab implements ChartSubscription {
        final Member member;
        final MarketKey key;
        final long id;
        final ChartSubscription chart;

        Tab(Member member, MarketKey key, long id, ChartSubscription chart) {
            this.member=member;
            this.key=key;
            this.id=id;
            this.chart=chart;
        }

        public View select(Venue venue) { return chart.select(venue); }
        public View view() { return chart.view(); }
        public boolean accepts(SubscriptionKey key,long generation) { return chart.accepts(key,generation); }
        public Optional<MarketEvent.Trade> latestTick(MarketKey key) { return chart.latestTick(key); }
        public void close() { tabs.remove(this); chart.close(); }
    }

    private static OrderBlock blocked() { return new OrderBlock(OrderBlock.Reason.MARKET_UNAVAILABLE); }

    private KiwoomBridge liveReceiver(MarketKey key) {
        if (key.venue()!=Venue.KRX) throw new OrderBlock(OrderBlock.Reason.ROUTE_UNAVAILABLE);
        if (!enabled || !(collector.orElse(null) instanceof KiwoomBridge bridge) || !bridge.real())
            throw blocked();
        return bridge;
    }

    // A user id alone cannot attest which login owns the selected chart.
    @Override public boolean eligible(long userId, MarketKey key) { return false; }

    @Override public Runnable selectionGuard(AccountSession login, MarketKey key) {
        liveReceiver(key);
        var feed = feed();
        if (login==null || feed.health().state()!=State.READY) throw blocked();
        long id = feed.status().feedId();
        var tab = tabs.stream().filter(t -> t.id==id && t.key.equals(key) && t.member.belongsTo(login))
                .findFirst().orElseThrow(KiwoomMarket::blocked);
        return () -> {
            var now = feed();
            if (!tabs.contains(tab) || !tab.member.belongsTo(login) || !now.current(id)
                    || now.health().state()!=State.READY) throw blocked();
        };
    }

    @Override public Supplier<Quote> prepareQuote(AccountSession login, MarketKey key, Duration maxAge) {
        var guard = selectionGuard(login,key);
        var bridge = liveReceiver(key);
        long id = bridge.status().feedId();
        return () -> {
            guard.run();
            return bridge.checked(id,key,maxAge);
        };
    }

    @Override public Optional<MarketEvent.Book> selectedBook(AccountSession login, MarketKey key) {
        try {
            return Optional.of(prepareQuote(login,key,Duration.ofSeconds(3)).get().book());
        } catch (OrderBlock unavailable) {
            return Optional.empty();
        }
    }

    @Override public Supplier<Instant> prepareCancellation(MarketKey key) {
        var bridge = liveReceiver(key);
        long id = bridge.status().feedId();
        return () -> bridge.cancelAt(id,key);
    }

    private static void check(MarketKey key, LocalDate day, BooleanSupplier valid) {
        if (!valid.getAsBoolean() || key.venue() != Venue.KRX || !day.equals(key.tradingDay())) throw unavailable();
    }
}
