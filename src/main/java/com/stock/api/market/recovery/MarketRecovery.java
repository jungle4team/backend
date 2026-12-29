package com.stock.api.market.recovery;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.NxtAfterMarket;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.model.TradeTick;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * One instance per authenticated account, symbol and trading day.
 * Feed callbacks carry the generation captured when the connection opened.
 * poll() is driven by an independent scheduler, never by incoming ticks alone.
 */
public final class MarketRecovery {
    public enum Channel { TRADE, BOOK }
    public enum State { BACKOFF, SUBSCRIBING, RECOVERING, LIVE, STALE, OBSERVING, STOPPED }
    public enum Connection { DISCONNECTED, CONNECTING, CONNECTED, STOPPED }
    public enum Freshness { UNAVAILABLE, RECOVERING, FRESH, STALE }
    public record Status(Connection connection, MarketPhase phase, Freshness freshness,
                         boolean canEvaluate) {}
    public enum Action { CONNECT_AND_SUBSCRIBE, FETCH_SNAPSHOT, CLOSE }
    public record Command(Action action, long generation, long request) {}

    public record Policy(long quietMs, long channelMs, long silenceMs, long responseMs) {
        public Policy {
            if (quietMs <= 0 || channelMs < quietMs || silenceMs <= channelMs || responseMs <= 0) {
                throw new IllegalArgumentException("Invalid feed timeouts");
            }
        }
    }

    private final EnumSet<Channel> channels;
    private final Policy policy;
    private final LongSupplier clock;
    private final EnumSet<Channel> pending = EnumSet.noneOf(Channel.class);
    private State state = State.BACKOFF;
    private long generation, request, deadline, lastFrame, tradeAt, bookAt;
    private long volume = -1;
    static final int BUFFER_LIMIT = 8192;
    private final ArrayDeque<TradeTick> buffered = new ArrayDeque<>();
    // A new baseline must cover any trades discarded before this request.
    private long discardedThrough = -1;

    private void discardBuffer() {
        for (TradeTick tick : buffered) {
            discardedThrough = Math.max(discardedThrough, tick.cumulativeVolume());
        }
        buffered.clear();
    }
    private boolean needsSnapshot, fetching, hasTrade, hasBook, closePending;
    private int failures;
    private Connection connection = Connection.DISCONNECTED;
    private MarketPhase phase = MarketPhase.UNKNOWN;
    private final LocalDate tradingDay;
    private LocalTime lastBookTime, lastTradeTime;
    private boolean twoSided;
    private long observedAt;
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private Clock exchangeClock;
    private Venue venue = Venue.KRX;

    public MarketRecovery(Policy policy, LongSupplier millis, LocalDate day, Channel channel,
                          Clock exchangeClock, Venue venue) {
        this(policy, millis, day, channel, exchangeClock);
        this.venue = Objects.requireNonNull(venue);
    }

    private boolean after(LocalTime time) {
        return venue == Venue.NXT && NxtAfterMarket.active(time);
    }

    private boolean nxtPrint(TradeTick tick) {
        return tick.phase() == MarketPhase.AFTER_HOURS && "20".equals(tick.operatingCode())
                && "N".equals(tick.haltCode()) && "0".equals(tick.hourCode()) && "3".equals(tick.marketCode());
    }

    /** Live feeds also have a wall clock. Recorded traces without a wall-time origin use elapsed time. */
    public MarketRecovery(Policy policy, LongSupplier monotonicMillis, LocalDate tradingDay, Clock exchangeClock) {
        this(policy, monotonicMillis, tradingDay);
        this.exchangeClock = Objects.requireNonNull(exchangeClock);
    }

    public MarketRecovery(Policy policy, LongSupplier monotonicMillis, LocalDate tradingDay) {
        this(policy, monotonicMillis, tradingDay, EnumSet.allOf(Channel.class));
    }

    /** A single channel can be fresh for display, but cannot independently authorize a price trigger. */
    public MarketRecovery(Policy policy, LongSupplier monotonicMillis, LocalDate tradingDay, Channel channel) {
        this(policy, monotonicMillis, tradingDay, EnumSet.of(channel));
    }

    public MarketRecovery(Policy policy, LongSupplier monotonicMillis, LocalDate tradingDay, Channel channel,
                          Clock exchangeClock) {
        this(policy, monotonicMillis, tradingDay, channel);
        this.exchangeClock = Objects.requireNonNull(exchangeClock);
    }

    private MarketRecovery(Policy policy, LongSupplier monotonicMillis, LocalDate tradingDay, EnumSet<Channel> channels) {
        this.channels = channels;
        this.tradingDay = Objects.requireNonNull(tradingDay);
        this.policy = Objects.requireNonNull(policy);
        this.clock = Objects.requireNonNull(monotonicMillis);
        deadline = clock.getAsLong();
    }

    private boolean connected() {
        return state != State.STOPPED && state != State.BACKOFF;
    }

    private void retry(long now) {
        discardBuffer();
        connection = Connection.DISCONNECTED;
        closePending = true;
        state = State.BACKOFF;
        deadline = now + Math.min(30_000L, 1000L << Math.min(failures, 5));
        failures = Math.min(5, failures + 1);
    }

    private void expire(long now) {
        if (!connected()) return;
        if (now - lastFrame >= policy.silenceMs()
                || ((state == State.SUBSCRIBING || fetching) && now >= deadline)) {
            retry(now);
        } else if (state == State.LIVE && !fresh(now)) {
            state = State.STALE;
        }
    }

    private boolean fresh(long now) {
        if (channels.size() == 1) {
            return channels.contains(Channel.TRADE) ? hasTrade && now - tradeAt < policy.channelMs()
                    : hasBook && now - bookAt < policy.channelMs();
        }
        return hasTrade && hasBook
                && now - Math.max(tradeAt, bookAt) < policy.quietMs()
                && now - Math.min(tradeAt, bookAt) < policy.channelMs();
    }

    /** Use the same exchange-time ages when two independent channels share a trigger. */
    public synchronized boolean hasRecentQuote() {
        long now = clock.getAsLong();
        expire(now);
        return state == State.LIVE && ((hasTrade && now - tradeAt < policy.quietMs())
                || (hasBook && now - bookAt < policy.quietMs()));
    }

    /** Returns one command, or null when there is nothing to dispatch. */
    public synchronized Command poll() {
        long now = clock.getAsLong();
        expire(now);
        if (closePending) {
            closePending = false;
            return new Command(Action.CLOSE, generation, 0);
        }
        if (state == State.BACKOFF && now >= deadline) {
            generation++;
            connection = Connection.CONNECTING;
            if (phase != MarketPhase.HALTED) phase = MarketPhase.UNKNOWN;
            twoSided = false;
            pending.addAll(channels);
            state = State.SUBSCRIBING;
            lastFrame = now;
            deadline = now + policy.responseMs();
            hasTrade = hasBook = fetching = false;
            needsSnapshot = channels.contains(Channel.TRADE);
            return new Command(Action.CONNECT_AND_SUBSCRIBE, generation, 0);
        }
        if (state == State.RECOVERING && needsSnapshot && !fetching) {
            fetching = true;
            deadline = now + policy.responseMs();
            return new Command(Action.FETCH_SNAPSHOT, generation, ++request);
        }
        return null;
    }

    public synchronized void disconnected(long id) {
        if (connected() && id == generation) retry(clock.getAsLong());
    }

    public synchronized void stop() {
        discardBuffer();
        if (connected()) closePending = true;
        state = State.STOPPED;
        connection = Connection.STOPPED;
    }

    public synchronized void opened(long id) {
        if (id == generation && state == State.SUBSCRIBING) connection = Connection.CONNECTED;
    }

    public synchronized void heartbeat(long id) {
        long now = clock.getAsLong();
        expire(now);
        if (id == generation && connected()) lastFrame = now;
    }

    public synchronized void subscribed(long id, Channel channel, boolean success) {
        long now = clock.getAsLong();
        expire(now);
        if (id != generation || state != State.SUBSCRIBING || !channels.contains(channel)) return;
        if (!success) {
            retry(now);
            return;
        }
        connection = Connection.CONNECTED;
        pending.remove(channel);
        lastFrame = now;
        if (pending.isEmpty()) state = State.RECOVERING;
    }

    private boolean awaiting(Command cmd) {
        return state == State.RECOVERING && fetching && cmd.action() == Action.FETCH_SNAPSHOT
                && cmd.generation() == generation && cmd.request() == request;
    }

    /** A market transition may have retired this request before a late failure arrives. */
    public synchronized boolean snapshotFailed(Command cmd) {
        if (!awaiting(cmd)) return false;
        retry(clock.getAsLong());
        return true;
    }

    /** Only call for a validated current-session snapshot. Never replay missed triggers. */
    public synchronized void snapshot(Command cmd, long cumulativeVolume) {
        long now = clock.getAsLong();
        expire(now);
        if (!awaiting(cmd)) return;
        if (cumulativeVolume < 0 || cumulativeVolume < volume) {
            retry(now);
            return;
        }
        long cursor = cumulativeVolume;
        if (cursor < discardedThrough) {
            retry(now);
            return;
        }
        // Only advance the volume fence. Buffered prices must never trigger callbacks.
        for (TradeTick tick : buffered) {
            if (tick.cumulativeVolume() <= cursor) continue;
            if (tick.cumulativeVolume() - cursor != tick.quantity()) {
                discardBuffer();
                fetching = false; // poll again with a new request id
                return;
            }
            cursor = tick.cumulativeVolume();
        }
        buffered.clear();
        volume = cursor;
        fetching = needsSnapshot = hasTrade = hasBook = false;
    }

    private boolean received(long id, long now) {
        expire(now);
        if (id != generation || !connected() || state == State.SUBSCRIBING) return false;
        lastFrame = now;
        return true;
    }

    // KIS sends HHmmss in Korea time. Charge delivery lag once, then age on the monotonic clock.
    private long deliveryLag(LocalTime time) {
        if (exchangeClock == null) return 0;
        long quotedAt = tradingDay.atTime(time).atZone(KST).toInstant().toEpochMilli();
        return exchangeClock.millis() - quotedAt;
    }

    // A non-continuous market may legitimately publish only quotes. Do not
    // infer a socket outage or authorize an order from such a quote.
    private void observe(MarketPhase next, long now) {
        discardBuffer();
        phase = next;
        observedAt = now;
        state = State.OBSERVING;
        hasTrade = hasBook = twoSided = fetching = false;
        needsSnapshot = channels.contains(Channel.TRADE);
    }

    /** No new prints is acceptable only on a synchronized, active trade channel.
     * Before the first accepted print, the REST baseline must cover every
     * discarded print. A prior live gap or halt still requires a new print. */
    public synchronized boolean synchronizedForLimit() {
        expire(clock.getAsLong());
        if (channels.size() != 1 || !channels.contains(Channel.TRADE) || connection != Connection.CONNECTED
                || needsSnapshot || fetching || volume < 0 || discardedThrough > volume) return false;
        // An earlier main-market snapshot alone cannot authorize an NXT after-market order.
        if (venue == Venue.NXT) return (state == State.LIVE || state == State.STALE)
                && hasTrade && phase == MarketPhase.AFTER_HOURS && lastTradeTime != null && after(lastTradeTime);
        if (state == State.RECOVERING) return phase == MarketPhase.UNKNOWN && lastTradeTime == null;
        return (state == State.LIVE || state == State.STALE) && hasTrade
                && phase == MarketPhase.REGULAR;
    }

    public synchronized boolean freshLimitBook(long limitMs) {
        long now = clock.getAsLong();
        expire(now);
        return channels.size() == 1 && channels.contains(Channel.BOOK) && connection == Connection.CONNECTED
                && state == State.LIVE && hasBook && now >= bookAt && now - bookAt < limitMs
                && phase == (venue == Venue.NXT ? MarketPhase.AFTER_HOURS : MarketPhase.REGULAR);
    }

    private boolean continuous(MarketPhase next) {
        phase = next;
        // Silence alone is not a volume gap. The next independent tick still checks its volume fence.
        if (state == State.STALE && channels.size() == 1) {
            state = State.RECOVERING;
        } else if (state == State.STALE || state == State.OBSERVING) {
            state = State.RECOVERING;
            needsSnapshot = channels.contains(Channel.TRADE);
        }
        return !needsSnapshot;
    }

    private void requireTradeSnapshot(long cumulative) {
        hasTrade = false;
        discardedThrough = Math.max(discardedThrough, cumulative);
        needsSnapshot = true;
        // Stale prints cannot resume a halt or an auction.
        if (state != State.OBSERVING) state = State.RECOVERING;
    }

    public synchronized boolean trade(long id, TradeTick tick) {
        long now = clock.getAsLong();
        if (!channels.contains(Channel.TRADE) || !received(id, now) || !tradingDay.equals(tick.date())) return false;
        if (lastTradeTime != null && tick.time().isBefore(lastTradeTime)) return false;
        long lag = deliveryLag(tick.time());
        if (lag < 0) {
            if (tick.phase() == MarketPhase.HALTED) observe(MarketPhase.HALTED, now);
            return false;
        }
        boolean nxtAfter = after(tick.time());
        if (nxtAfter ? !nxtPrint(tick) : tick.phase() != MarketPhase.REGULAR) {
            // A halt can be valid even when the cumulative volume has not changed.
            lastTradeTime = tick.time();
            observe(tick.phase(), now - lag);
            // State-only notices (including a zero-volume halt) are not trades for candle consumers.
            return tick.price() > 0 && tick.quantity() > 0 && tick.cumulativeVolume() >= tick.quantity();
        }

        long cumulative = tick.cumulativeVolume(), quantity = tick.quantity();
        if (tick.price() <= 0 || quantity <= 0 || cumulative < quantity || cumulative <= volume) {
            return false;
        }
        // An older trade must not override a newer indicative quote.
        if (state == State.OBSERVING && lastBookTime != null && tick.time().isBefore(lastBookTime)) {
            return false;
        }
        if (lag >= policy.channelMs()) {
            // An expired print is not silence. Even before the first accepted trade it
            // raises the minimum REST baseline. Keep an in-flight request and validate
            // its response against the latest discarded volume in snapshot().
            requireTradeSnapshot(cumulative);
            return false;
        }
        if (!continuous(tick.phase())) {
            if (fetching && buffered.size() < BUFFER_LIMIT) {
                buffered.addLast(tick);
            } else {
                discardedThrough = Math.max(discardedThrough, cumulative);
                if (fetching) {
                    discardBuffer();
                    fetching = false;
                }
            }
            return false;
        }
        if (cumulative - volume != quantity) {
            requireTradeSnapshot(cumulative);
            return false;
        }
        // Rejected and buffered rows must not move the live ordering fence.
        lastTradeTime = tick.time();
        volume = cumulative;
        tradeAt = now - lag;
        hasTrade = true;
        promote(now);
        return true;
    }

    public synchronized boolean book(long id, OrderBook book) {
        long now = clock.getAsLong();
        if (!channels.contains(Channel.BOOK) || !received(id, now)) return false;
        if (lastBookTime != null && book.time().isBefore(lastBookTime)) return false;
        long lag = deliveryLag(book.time());
        if (lag < 0) return false;
        lastBookTime = book.time();
        // A book has no TRHT_YN. It cannot confirm a trading resumption.
        // H0NXASP0 lacks the trade market suffix. A book cannot authorize a trade.
        boolean nxtBook = after(book.time()) && book.phase() == MarketPhase.UNKNOWN
                && "0".equals(book.hourCode()) && "".equals(book.marketCode());
        if (phase == MarketPhase.HALTED || (!nxtBook && book.phase() != MarketPhase.REGULAR)) {
            observe(phase == MarketPhase.HALTED ? phase : book.phase(), now - lag);
            return true;
        }
        if (lag >= policy.channelMs()) {
            hasBook = false;
            return false;
        }
        if (!continuous(nxtBook ? MarketPhase.AFTER_HOURS : book.phase())) return false;
        twoSided = book.hasExecutableTop();
        bookAt = now - lag;
        hasBook = true;
        promote(now);
        return true;
    }

    private void promote(long now) {
        if (fresh(now)) {
            state = State.LIVE;
            failures = 0;
        }
    }

    public synchronized State state() {
        expire(clock.getAsLong());
        return state;
    }

    public synchronized Status status() {
        long now = clock.getAsLong();
        expire(now);
        Freshness freshness = switch (state) {
            case LIVE -> Freshness.FRESH;
            case STALE -> Freshness.STALE;
            case OBSERVING -> now - observedAt < policy.quietMs() ? Freshness.FRESH : Freshness.STALE;
            case RECOVERING -> Freshness.RECOVERING;
            default -> Freshness.UNAVAILABLE;
        };
        return new Status(connection, phase, freshness,
                channels.size() == 2 && state == State.LIVE && phase == MarketPhase.REGULAR && twoSided);
    }

    public synchronized boolean isCurrent(long id) {
        expire(clock.getAsLong());
        return id == generation && connected() && state != State.SUBSCRIBING;
    }

    /** Price-trigger prerequisite only. An order still needs its own checks. */
    public synchronized boolean canEvaluate(long id) {
        return id == generation && status().canEvaluate();
    }
}
