package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.recovery.MarketRecovery.*;
import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.ObjectMapper;

/**
 * Streaming playback of a local demo.jsonl. One instance per demo room, no network client.
 * Start paused, acquire leases and then call play. Create a new room for a rewind.
 */
public final class ReplayMarketProvider implements MarketDataProvider {
    private static final ObjectMapper JSON = new ObjectMapper();
    private record Row(Instant at, long gen, MarketKey.Venue venue, String type, String[] fields) {}

    private final BufferedReader input;
    private final long scope;
    private final ApplicationEventPublisher publisher;
    private final ReplayClock clock;
    private final LocalDate tradingDay;
    private final Map<SubscriptionKey, Integer> subscriptions = new HashMap<>();
    private final Map<MarketKey, ReplayState> states = new HashMap<>();
    private final Policy policy;
    private final KisChartRegistry charts;
    private Row next;
    private long generation;
    private ScheduledExecutorService player;
    private long lastNanos;
    private int speed = 1;
    private boolean closed;
    private RuntimeException failure;

    public ReplayMarketProvider(Path tape, long scope, Policy policy, ApplicationEventPublisher publisher)
            throws IOException {
        this(tape, scope, policy, publisher, LocalTime.MIN);
    }

    public ReplayMarketProvider(Path tape, long scope, Policy policy, ApplicationEventPublisher publisher,
                                LocalTime startAt) throws IOException {
        if (scope <= 0) throw new IllegalArgumentException("Invalid demo scope");
        this.scope = scope;
        this.policy = Objects.requireNonNull(policy);
        this.publisher = Objects.requireNonNull(publisher);
        input = Files.newBufferedReader(tape);
        try {
            next = read(null);
            if (next == null) throw new IllegalArgumentException("Empty tape");
            tradingDay = LocalDate.ofInstant(next.at(), KST);
            var start = tradingDay.atTime(startAt).atZone(KST).toInstant();
            while (next.at().isBefore(start)) {
                next = read(next);
                if (next == null) throw new IllegalArgumentException("No frames at or after start");
            }
            clock = new ReplayClock(next.at());
            charts = new KisChartRegistry(this, scope, policy, clock::millis);
        } catch (RuntimeException e) {
            input.close();
            throw e;
        }
    }

    @Override public Source source() { return Source.REPLAY; }
    @Override public Clock clock() { return clock; }
    public synchronized boolean finished() { return next == null && failure == null; }
    public synchronized boolean playing() { return player != null; }
    public synchronized RuntimeException failure() { return failure; }

    private Row read(Row previous) {
        try {
            String line = input.readLine();
            if (line == null) return null;
            Row row = JSON.readValue(line, Row.class);
            int width = switch (row.type()) {
                case "trade" -> KisLayout.Trade.WIDTH;
                case "book" -> KisLayout.Book.WIDTH;
                default -> throw new IllegalArgumentException("Unknown quote type");
            };
            if (row.gen() <= 0 || row.fields().length != width || row.at() == null || row.venue() == null
                    || previous != null && (row.gen() < previous.gen() || row.at().isBefore(previous.at())
                    || !LocalDate.ofInstant(row.at(), KST).equals(tradingDay)))
                throw new IllegalArgumentException("Invalid tape sequence or layout");
            return row;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized KisChartSubscription openChart(MarketKey initial) {
        return charts.open(initial);
    }

    @Override public synchronized Lease acquire(SubscriptionKey key) {
        if (closed || finished()) throw new IllegalStateException("Inactive playback");
        if (key.source() != source() || key.accountId() != scope || !tradingDay.equals(key.market().tradingDay()))
            throw new IllegalArgumentException("Wrong demo scope or trading day");
        subscriptions.merge(key, 1, Integer::sum);
        return new Lease() {
            private boolean released;
            public SubscriptionKey key() { return key; }
            public boolean isCurrent(long id) {
                synchronized (ReplayMarketProvider.this) {
                    return !released && !closed && !finished() && id == generation && id > 0;
                }
            }
            public boolean canEvaluate(long id) {
                synchronized (ReplayMarketProvider.this) {
                    var state = states.get(key.market());
                    return isCurrent(id) && state != null && state.status(key.channel()).canEvaluate();
                }
            }
            public void close() {
                synchronized (ReplayMarketProvider.this) {
                    if (released) return;
                    released = true;
                    subscriptions.computeIfPresent(key, (k, n) -> n == 1 ? null : n - 1);
                    if (!subscriptions.containsKey(key)) {
                        charts.forget(key);
                        var state = states.get(key.market());
                        if (state != null) state.release(key.channel());
                    }
                }
            }
        };
    }

    /** Real elapsed time controls playback only. Login, tokens and session expiry use system time. */
    public synchronized void play(int multiplier) {
        if (multiplier != 1 && multiplier != 2 && multiplier != 5)
            throw new IllegalArgumentException("Expected 1x, 2x or 5x");
        if (closed || finished()) throw new IllegalStateException("Inactive playback");
        speed = multiplier;
        if (player != null) return;
        lastNanos = System.nanoTime();
        player = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon()
                .name("market-replay").factory());
        var owner = player;
        player.scheduleWithFixedDelay(() -> tick(owner), 0, 10, TimeUnit.MILLISECONDS);
    }

    private synchronized void tick(ScheduledExecutorService owner) {
        if (player != owner) return;
        long now = System.nanoTime();
        long elapsed = now - lastNanos;
        lastNanos = now;
        pump(Duration.ofNanos(elapsed).multipliedBy(speed));
    }

    public synchronized void pause() {
        if (player != null) player.shutdown();
        player = null;
    }

    /** Manual deterministic stepping in market time while paused. No wall-clock sleeps. */
    public synchronized void advance(Duration duration) {
        if (closed || playing() || duration.isNegative()) throw new IllegalStateException("Cannot step replay");
        pump(duration);
    }

    private void pump(Duration duration) {
        Instant target = clock.instant().plus(duration);
        try {
            while (!closed && next != null && !next.at().isAfter(target)) {
                clock.advanceTo(next.at());
                charts.expire();
                if (generation != next.gen()) {
                    generation = next.gen();
                    states.clear();
                }
                publish(next);
                if (!closed) next = read(next);
            }
            if (next == null) {
                pause();
                input.close();
            } else if (!closed) {
                clock.advanceTo(target);
                charts.expire();
            }
        } catch (IOException e) {
            fail(new UncheckedIOException(e));
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    private void fail(RuntimeException error) {
        failure = error;
        close();
        throw error;
    }

    private void publish(Row row) {
        var market = new MarketKey(row.fields()[0], row.venue(), tradingDay);
        var channel = "trade".equals(row.type()) ? Channel.TRADE : Channel.BOOK;
        var key = new SubscriptionKey(scope, market, channel, source());
        if (!subscriptions.containsKey(key)) return;
        var state = states.computeIfAbsent(market, ignored -> new ReplayState());
        var quote = new KisQuote(row.fields(), 0);
        if ("trade".equals(row.type())) {
            var tick = quote.trade();
            if (!tradingDay.equals(tick.date()) || tick.price() <= 0 || tick.quantity() <= 0
                    || tick.cumulativeVolume() < tick.quantity()) throw new IllegalArgumentException("Invalid tick");
            var status = state.trade(tick);
            var event = new MarketEvent.Trade(key, generation, row.at(), status, tick);
            charts.trade(event);
            publisher.publishEvent(event);
        } else {
            var book = quote.book(row.venue());
            state.book(book);
            var event = new MarketEvent.Book(key, generation, row.at(), state.status(channel), book);
            charts.book(event);
            publisher.publishEvent(event);
        }
    }

    /** No REST recovery during playback. Require fresh evidence from both channels after a gap. */
    private final class ReplayState {
        private long volume = -1;
        private Instant tradeAt, bookAt;
        private MarketPhase tradePhase = MarketPhase.UNKNOWN, bookPhase = MarketPhase.UNKNOWN;
        private boolean twoSided;

        Status trade(TradeTick tick) {
            // Retain out-of-order rows for candle reconstruction, but never trigger from them.
            if (tick.phase() == MarketPhase.REGULAR && tick.cumulativeVolume() <= volume)
                return new Status(Connection.CONNECTED, tradePhase, Freshness.STALE, false);
            boolean gap = volume >= 0 && tick.cumulativeVolume() - volume != tick.quantity();
            volume = Math.max(volume, tick.cumulativeVolume());
            tradePhase = tick.phase();
            if (gap || tradePhase != MarketPhase.REGULAR) twoSided = false;
            tradeAt = gap ? null : clock.instant();
            return status(Channel.TRADE);
        }

        void book(OrderBook book) {
            bookPhase = book.phase();
            twoSided = book.hasBothSides() && book.asks().getFirst().price() > book.bids().getFirst().price()
                    && book.asks().getFirst().quantity() > 0 && book.bids().getFirst().quantity() > 0;
            bookAt = clock.instant();
        }

        void release(Channel channel) {
            if (channel == Channel.TRADE) {
                tradeAt = null;
                volume = -1;
            } else bookAt = null;
        }

        Status status(Channel channel) {
            var last = channel == Channel.TRADE ? tradeAt : bookAt;
            var phase = channel == Channel.TRADE ? tradePhase : bookPhase;
            var freshness = last == null ? Freshness.RECOVERING
                    : Duration.between(last, clock.instant()).toMillis() >= policy.channelMs()
                    ? Freshness.STALE : Freshness.FRESH;
            boolean ready = tradeAt != null && bookAt != null && twoSided
                    && tradePhase == MarketPhase.REGULAR && bookPhase == MarketPhase.REGULAR;
            if (ready) {
                long tradeAge = Duration.between(tradeAt, clock.instant()).toMillis();
                long bookAge = Duration.between(bookAt, clock.instant()).toMillis();
                ready = Math.min(tradeAge, bookAge) < policy.quietMs()
                        && Math.max(tradeAge, bookAge) < policy.channelMs();
            }
            return new Status(Connection.CONNECTED, phase, freshness, ready);
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        pause();
        charts.close();
        subscriptions.clear();
        states.clear();
        try { input.close(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
