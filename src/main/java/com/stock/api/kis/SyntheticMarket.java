package com.stock.api.kis;

import com.stock.api.market.candle.*;
import com.stock.api.market.model.*;
import com.stock.api.market.recovery.MarketRecovery.*;
import com.stock.api.market.stream.*;
import com.stock.api.market.web.MarketAccess;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;

import static com.stock.api.market.model.MarketKey.Venue.*;
import static com.stock.api.market.model.MarketPhase.REGULAR;

/** One loopback quote room. Synthetic ticks never authorize execution or touch brokerage credentials. */
public final class SyntheticMarket implements MarketDataProvider {
    private static final long ROOM = 1;
    private static final Policy POLICY = new Policy(5000, 10000, 90000, 12000);
    private static final Status STATUS = new Status(Connection.CONNECTED, REGULAR, Freshness.FRESH, false);
    private final ApplicationEventPublisher events;
    private final LocalDate day;
    private final ReplayClock clock;
    private final KisChartRegistry charts;
    private final Map<MarketKey, Series> series = new HashMap<>();
    private long nextGeneration;
    private int second;
    private volatile boolean closed;

    public SyntheticMarket(LocalDate day, ApplicationEventPublisher events) {
        this.events = Objects.requireNonNull(events);
        this.day = day;
        clock = new ReplayClock(day.atTime(9, 0).atZone(KST).toInstant());
        charts = new KisChartRegistry(this, ROOM, POLICY, clock::millis);
    }

    @Override public Source source() { return Source.REPLAY; }
    @Override public Clock clock() { return clock; }

    public MarketAccess.Scope scope() {
        return new MarketAccess.Scope(ROOM, source(), day, clock, POLICY.channelMs(), this::open,
                this::before, () -> !closed);
    }

    private synchronized KisChartSubscription open(MarketKey key) {
        if (closed) throw new IllegalStateException("Closed room");
        return charts.open(key);
    }

    private synchronized List<MinuteCandle> before(MarketKey key, Optional<LocalTime> before, int limit) {
        var active = series.get(key);
        if (closed || active == null) throw new IllegalStateException("Expired subscription");
        return active.history.before(key, before, limit);
    }

    @Override public synchronized Lease acquire(SubscriptionKey key) {
        if (closed || key.source() != source() || key.accountId() != ROOM || !day.equals(key.market().tradingDay()))
            throw new IllegalArgumentException("Wrong demo room");
        var active = series.computeIfAbsent(key.market(), Series::new);
        active.refs.merge(key.channel(), 1, Integer::sum);
        return new Lease() {
            private boolean released;
            public SubscriptionKey key() { return key; }
            public boolean isCurrent(long generation) {
                synchronized (SyntheticMarket.this) {
                    return !closed && !released && active.generation == generation;
                }
            }
            public boolean canEvaluate(long generation) { return false; }
            public void close() {
                synchronized (SyntheticMarket.this) {
                    if (released) return;
                    released = true;
                    if (active.refs.compute(key.channel(), (c, n) -> n == 1 ? null : n - 1) == null)
                        charts.forget(key);
                    if (active.refs.isEmpty()) series.remove(key.market(), active);
                }
            }
        };
    }

    /** One second of market time. Empty rooms stay paused. */
    public synchronized void step() {
        if (closed || series.isEmpty()) return;
        if (second >= 6 * 3600 + 30 * 60) {
            close();
            return;
        }
        var now = day.atTime(9, 0).plusSeconds(second).atZone(KST);
        clock.advanceTo(now.toInstant());
        charts.expire();
        for (var active : List.copyOf(series.values())) active.publish(now.toLocalTime());
        second++;
    }

    @Override public synchronized void close() {
        closed = true;
        charts.close();
        series.clear();
    }

    private final class Series {
        final long generation = ++nextGeneration;
        final EnumMap<Channel, Integer> refs = new EnumMap<>(Channel.class);
        final ReplayCandles history = new ReplayCandles();
        final MarketKey market;
        final SubscriptionKey trades;
        final CandleTimeline timeline;

        Series(MarketKey key) {
            market = key;
            trades = new SubscriptionKey(ROOM, key, Channel.TRADE, source());
            timeline = new CandleTimeline(key, source(), clock, Duration.ZERO,
                    (m, from, to) -> Optional.empty(), history);
        }

        void publish(LocalTime time) {
            var venue = market.venue();
            // Alternating executions. The integrated stream is the union of the two venues.
            var executing = second % 2 == 0 ? KRX : NXT;
            long volume = switch (venue) {
                case KRX -> second / 2L + 1;
                case NXT -> (second + 1L) / 2;
                case INTEGRATED -> second + 1L;
            };
            long price = 100_000L + 100L * (Math.floorMod(market.symbol().hashCode(), 500) + second % 11);
            if (refs.containsKey(Channel.TRADE)) {
                timeline.advance(this::candle);
                if (venue == INTEGRATED || venue == executing) {
                    var tick = new TradeTick(market.symbol(), day, time, price, 1, volume,
                            0, "20", "N", "0", "2", REGULAR, null, null);
                    var event = new MarketEvent.Trade(trades, generation, clock.instant(), STATUS, tick);
                    charts.trade(event);
                    timeline.accept(event);
                    events.publishEvent(event);
                    timeline.preview(time.truncatedTo(ChronoUnit.MINUTES)).ifPresent(row -> {
                        history.save(row);
                        candle(row);
                    });
                }
            }
            if (refs.containsKey(Channel.BOOK)) {
                var asks = new ArrayList<OrderBook.Level>(10);
                var bids = new ArrayList<OrderBook.Level>(10);
                for (int i = 1; i <= 10; i++) {
                    asks.add(new OrderBook.Level(price + 100L * i, 10));
                    bids.add(new OrderBook.Level(price - 100L * i, 15));
                }
                var book = new OrderBook(market.symbol(), time, asks, bids, 100, 150, 0, 0,
                        volume, "0", "2", REGULAR);
                var key = new SubscriptionKey(ROOM, market, Channel.BOOK, source());
                var event = new MarketEvent.Book(key, generation, clock.instant(), STATUS, book);
                charts.book(event);
                events.publishEvent(event);
            }
        }

        void candle(MinuteCandle row) {
            events.publishEvent(new MarketCandle(trades, generation, clock.instant(), row));
        }
    }
}
