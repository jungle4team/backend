package com.stock.api.kis;

import com.stock.api.market.candle.CandleStore;
import com.stock.api.market.candle.CandleTimeline;
import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.*;
import com.stock.api.market.stream.LiveMarketHealth.ManualStatus;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.recovery.MarketRecovery.*;
import com.stock.api.market.stream.*;
import com.stock.api.market.subscription.MarketGap;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.context.ApplicationEventPublisher;

/** One authenticated domestic market feed. All socket callbacks and subscription mutations share one monitor. */
public final class KisMarketProvider implements MarketDataProvider {
    private final KisMarketClient client;
    // Legacy subscription namespace. Shared quotes use a feed ID, private notices use an account ID.
    private final long accountId;
    private final String appKey, secret;
    private final Policy policy;
    private final Supplier<CompletableFuture<String>> token;
    private final ApplicationEventPublisher publisher;
    private final Clock clock;
    private final LongSupplier millis;
    private final int capacity;
    private final ScheduledExecutorService timer;
    private final Map<KisFrames.Route, Slot> slots = new LinkedHashMap<>();
    private final KisChartRegistry charts;
    private KisChartFeed candles;
    private KisExecutionFeed executions;
    private final Deque<Request> queue = new ArrayDeque<>();
    private record Request(Slot slot, boolean register) {}
    private Request pending;
    private Connection active;
    private long sequence, deadline, retryAt, sendAt;
    private int failures;
    private boolean closed;

    public KisMarketProvider(KisMarketClient client, long accountId, String appKey, String secret,
                             Policy policy, Supplier<CompletableFuture<String>> token,
                             ApplicationEventPublisher publisher) {
        this(client, accountId, appKey, secret, policy, token, publisher, 41);
    }

    /** Each distinct symbol, venue and channel consumes one upstream registration. */
    public KisMarketProvider(KisMarketClient client, long accountId, String appKey, String secret,
                             Policy policy, Supplier<CompletableFuture<String>> token,
                             ApplicationEventPublisher publisher, int capacity) {
        this(client, accountId, appKey, secret, policy, token, publisher, capacity, Clock.system(KST),
                () -> System.nanoTime() / 1_000_000, true);
    }

    KisMarketProvider(KisMarketClient client, long accountId, String appKey, String secret,
                      Policy policy, Supplier<CompletableFuture<String>> token,
                      ApplicationEventPublisher publisher, int capacity, Clock clock, LongSupplier millis,
                      boolean scheduled) {
        if (accountId <= 0 || capacity < 1 || appKey.isBlank() || secret.isBlank())
            throw new IllegalArgumentException("Invalid feed configuration");
        this.client = client;
        this.accountId = accountId;
        this.appKey = appKey;
        this.secret = secret;
        this.policy = Objects.requireNonNull(policy);
        this.token = Objects.requireNonNull(token);
        this.publisher = Objects.requireNonNull(publisher);
        this.capacity = capacity;
        this.clock = clock;
        this.millis = millis;
        charts = new KisChartRegistry(this, accountId, policy, millis);
        retryAt = sendAt = millis.getAsLong();
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("kis-account").factory());
        client.track(this);
        if (scheduled) timer.scheduleWithFixedDelay(this::tick, 0, 50, TimeUnit.MILLISECONDS);
    }

    @Override public Source source() { return Source.LIVE; }
    @Override public Clock clock() { return clock; }
    long accountId() { return accountId; }

    private java.time.Instant lastTradeAt, lastBookAt;

    synchronized MarketFeedHealth.Snapshot marketSnapshot() {
        if (slots.isEmpty()) return new MarketFeedHealth.Snapshot(MarketFeedHealth.State.IDLE);
        if (closed || active == null || active.socket == null)
            return new MarketFeedHealth.Snapshot(MarketFeedHealth.State.DISCONNECTED);
        var cutoff = clock.instant().minusMillis(policy.silenceMs());
        MarketFeedHealth.State state;
        if (millis.getAsLong() - active.lastFrame >= policy.silenceMs()) state = MarketFeedHealth.State.STALE;
        else if (lastTradeAt == null && lastBookAt == null) state = MarketFeedHealth.State.RECOVERING;
        else if ((lastTradeAt != null && lastTradeAt.isAfter(cutoff))
                || (lastBookAt != null && lastBookAt.isAfter(cutoff))) state = MarketFeedHealth.State.READY;
        else state = MarketFeedHealth.State.STALE;
        return new MarketFeedHealth.Snapshot(state, lastTradeAt, lastBookAt);
    }

    synchronized boolean executionFeedConnected() {
        return executionSnapshot().connected();
    }

    synchronized ExecutionFeedStatus.Snapshot executionSnapshot() {
        if (closed || executions == null || !executions.current()) return ExecutionFeedStatus.Snapshot.IDLE;
        return executions.snapshot(active != null && active.socket != null
                && millis.getAsLong() - active.lastFrame < policy.silenceMs());
    }

    /** Bind before the first subscription using the server feed ID and its lifetime check. */
    public synchronized KisChartFeed bindCharts(long verifiedAccountId, BooleanSupplier activeAccount,
                                               CandleStore store, CandleTimeline.HistoryRepair repair) {
        if (closed || candles != null || !slots.isEmpty() || verifiedAccountId != accountId)
            throw new IllegalStateException("Cannot bind chart feed");
        candles = new KisChartFeed(this, activeAccount, store, repair, policy.channelMs());
        return candles;
    }

    // Only sample subscription state under the provider lock. History and persistence run outside it.
    synchronized long candleGeneration(SubscriptionKey key) {
        var market = key.market();
        var slot = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.TRADE));
        return !closed && slot != null && slot.key.equals(key) && slot.current()
                && slot.recovery.isCurrent(slot.local) ? slot.generation : 0;
    }

    synchronized Optional<MinuteCandle> currentMinute(MarketKey market) {
        var slot = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.TRADE));
        if (slot == null || slot.series == null || !market.equals(slot.key.market())) return Optional.empty();
        var latest = slot.series.preview();
        return latest != null && latest.generation() == candleGeneration(slot.key)
                ? Optional.of(latest.candle()) : Optional.empty();
    }

    void publishMinute(MarketCandle event) {
        if (event.generation() == candleGeneration(event.key())) publisher.publishEvent(event);
    }

    synchronized void bindExecutions(KisCredentials credentials, KisExecutionSession session,
                                     BooleanSupplier activeAccount) {
        if (closed || executions != null || !slots.isEmpty() || active != null
                || !KisCredentials.REAL.equals(credentials.environment())
                || !appKey.equals(credentials.appKey()) || !secret.equals(credentials.appSecret())
                || accountId != session.scope().account().id() || !LocalDate.now(clock).equals(session.scope().day()))
            throw new IllegalStateException("Cannot bind execution feed");
        executions = new KisExecutionFeed(credentials.htsId(), session, activeAccount, clock);
    }

    public static final class CapacityExceeded extends IllegalStateException {
        private CapacityExceeded() { super("Insufficient subscription capacity"); }
    }

    /** Hold the three trade feeds for the tab lifetime. Only the displayed book changes. */
    public synchronized KisChartSubscription openChart(MarketKey initial) {
        return charts.open(initial);
    }

    @Override public synchronized Lease acquire(SubscriptionKey key) {
        if (closed) throw new IllegalStateException("Closed provider");
        var market = key.market();
        if (key.source() != source() || accountId != key.accountId()
                || !LocalDate.now(clock).equals(market.tradingDay()))
            throw new IllegalArgumentException("Unsupported live subscription");
        var route = new KisFrames.Route(market.symbol(), market.venue(), key.channel());
        var owned = slots.computeIfAbsent(route, r -> {
            if (slots.size() + (executions == null ? 0 : 1) >= capacity) throw new CapacityExceeded();
            var slot = new Slot(r, key);
            if (active != null) queue.addLast(new Request(slot, true));
            return slot;
        });
        if (!owned.key.equals(key)) throw new IllegalStateException("Previous trading day still active");
        owned.users++;
        return new Lease() {
            private boolean released;
            public SubscriptionKey key() { return key; }
            public boolean isCurrent(long generation) {
                synchronized (KisMarketProvider.this) {
                    return !released && owned.generation == generation && owned.current()
                            && owned.recovery.isCurrent(owned.local);
                }
            }
            public boolean canEvaluate(long generation) {
                synchronized (KisMarketProvider.this) {
                    return isCurrent(generation) && eligible(owned.key.market());
                }
            }
            public void close() {
                synchronized (KisMarketProvider.this) {
                    if (released || closed) return;
                    released = true;
                    if (--owned.users > 0) return;
                    slots.remove(route, owned);
                    charts.forget(key);
                    owned.checkpoint = null;
                    owned.recovery.stop();
                    if (owned.series != null) owned.series.release();
                    if (slots.isEmpty() && executions == null) detach();
                    else if (active != null) {
                        queue.removeIf(r -> r.slot == owned);
                        if (owned.registered || pending != null && pending.slot == owned && pending.register)
                            queue.addFirst(new Request(owned, false));
                    }
                }
            }
        };
    }

    synchronized ManualStatus manualLimit(MarketKey market) {
        if (closed || !market.tradingDay().equals(LocalDate.now(clock))
                || market.venue() == MarketKey.Venue.INTEGRATED)
            return ManualStatus.WRONG_VIEW;
        var trades = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.TRADE));
        var books = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.BOOK));
        if (trades == null || books == null || !trades.current() || !books.current()
                || !trades.key.market().equals(market) || !books.key.market().equals(market))
            return ManualStatus.DISCONNECTED;
        if (trades.gapReported || !trades.recovery.synchronizedForLimit()) return ManualStatus.TRADE_UNSAFE;
        if (!books.recovery.freshLimitBook(3000)) return ManualStatus.BOOK_STALE;
        if (!books.twoSided) return ManualStatus.BOOK_EMPTY;
        return ManualStatus.READY;
    }

    synchronized boolean eligible(MarketKey market) {
        if (closed || market.venue() != MarketKey.Venue.KRX || !market.tradingDay().equals(LocalDate.now(clock))) return false;
        var trades = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.TRADE));
        var books = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.BOOK));
        return trades != null && books != null && trades.regular() && books.regular() && books.twoSided
                && (trades.recovery.hasRecentQuote() || books.recovery.hasRecentQuote());
    }

    synchronized void tick() {
        if (closed || slots.isEmpty() && executions == null) return;
        long now = millis.getAsLong();
        try {
            if (executions != null) {
                if (!executions.current()) {
                    if (active != null) disconnect();
                    return;
                }
                executions.poll(now);
            }
            charts.expire();
            if (active == null) {
                if (now < retryAt) return;
                active = new Connection();
                deadline = now + policy.responseMs();
                slots.values().forEach(slot -> queue.addLast(new Request(slot, true)));
                active.connect();
                return;
            }
            if (pending != null && pending.register && pending.slot.users == 0 && now >= deadline) {
                // An abandoned switch may still have registered upstream. Its release is queued first.
                pending = null;
            }
            if ((pending != null || active.socket == null) && now >= deadline) {
                if (executions != null) executions.failure("CONNECT_TIMEOUT");
                disconnect();
                return;
            }
            if (active.socket == null) return;
            if (now - active.lastFrame >= policy.silenceMs()) {
                if (executions != null) executions.failure("SILENCE");
                disconnect();
                return;
            }
            if (executions != null && now >= sendAt && executions.needsSubscription(now)) {
                sendAt = now + 350;
                active.sendExecutions(now);
                if (active == null) return;
            }
            if (pending == null && !queue.isEmpty() && now >= sendAt) {
                pending = queue.removeFirst();
                deadline = now + policy.responseMs();
                sendAt = now + 350;
                if (pending.register && pending.slot.key.channel() == Channel.BOOK)
                    charts.bookSent(pending.slot.key, now);
                active.send(pending);
            }
            for (var slot : List.copyOf(slots.values())) {
                if (slot.registered && slot.current()) slot.poll();
                else if (slot.retry && now >= slot.retryAfter) {
                    slot.retry = false;
                    queue.addLast(new Request(slot, true));
                }
            }
        } catch (RuntimeException failure) { disconnect(); }
    }

    private void detach() {
        var old = active;
        active = null;
        lastTradeAt = lastBookAt = null;
        pending = null;
        queue.clear();
        charts.disconnected();
        if (executions != null) executions.disconnected();
        if (old != null && old.socket != null) old.socket.abort();
    }

    private void disconnect() {
        if (active == null) return;
        detach();
        retryAt = millis.getAsLong() + Math.min(30_000L, 1000L << Math.min(failures, 5));
        failures = Math.min(5, failures + 1);
        for (var slot : List.copyOf(slots.values())) {
            slot.checkpoint = null;
            slot.registered = slot.retry = false;
            slot.recovery.disconnected(slot.local);
            slot.gap();
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        timer.shutdownNow();
        if (executions != null) executions.close();
        if (candles != null) candles.stop();
        charts.close();
        detach();
        slots.values().forEach(s -> s.recovery.stop());
        slots.clear();
        client.release(this);
    }

    private final class Slot implements KisFrames.Receiver {
        final KisFrames.Route route;
        final SubscriptionKey key;
        final MarketRecovery recovery;
        final KisChartFeed.Series series;
        long local, generation, retryAfter, socketSignal;
        int users;
        boolean gapReported, registered, retry, twoSided;
        Checkpoint checkpoint;

        Slot(KisFrames.Route route, SubscriptionKey key) {
            this.route = route;
            this.key = key;
            series = candles != null && key.channel() == Channel.TRADE ? candles.new Series(key) : null;
            recovery = new MarketRecovery(policy, millis, key.market().tradingDay(), key.channel(), clock, key.market().venue());
        }

        boolean current() {
            return registered && active != null && slots.get(route) == this
                    && key.market().tradingDay().equals(LocalDate.now(clock));
        }

        boolean regular() {
            var status = recovery.status();
            return current() && status.connection() == MarketRecovery.Connection.CONNECTED
                    && status.phase() == MarketPhase.REGULAR && status.freshness() == Freshness.FRESH;
        }

        Status status() {
            var state = recovery.status();
            return new Status(state.connection(), state.phase(), state.freshness(), eligible(key.market()));
        }

        void gap() {
            if (generation == 0 || gapReported || key.channel() != Channel.TRADE) return;
            gapReported = true;
            charts.forget(key);
            var gap = new MarketGap(key, generation, clock.instant());
            if (series != null) series.gap(gap.detectedAt());
            publisher.publishEvent(gap);
        }

        void poll() {
            // Other markets may keep the shared transport busy for minutes while this venue is quiet.
            // A transport heartbeat never updates tradeAt/bookAt or permits a stale order evaluation.
            if (active.lastFrame != socketSignal) {
                socketSignal = active.lastFrame;
                recovery.heartbeat(local);
            }
            for (var cmd = recovery.poll(); cmd != null; cmd = recovery.poll()) {
                switch (cmd.action()) {
                    case CLOSE -> {
                        checkpoint = null;
                        gap();
                    }
                    case CONNECT_AND_SUBSCRIBE -> {
                        local = cmd.generation();
                        generation = ++sequence;
                        recovery.opened(local);
                        recovery.subscribed(local, key.channel(), true);
                    }
                    case FETCH_SNAPSHOT -> checkpoint = new Checkpoint(cmd);
                }
            }
            // Demand may change without either REST response arriving.
            if (checkpoint != null) checkpoint.advance();
        }

        // Trade ACK can precede book ACK. Count held subscriptions, including those being restored.
        private Slot matchingBook() {
            var market = key.market();
            var book = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.BOOK));
            return book != null && book.key.market().equals(market) ? book : null;
        }

        /** One price fence per recovery command. Book ownership can change independently. */
        private final class Checkpoint {
            final MarketRecovery.Command command;
            CompletableFuture<String> access;
            CompletableFuture<Long> price;
            Slot book;
            CompletableFuture<Void> validation;
            CompletableFuture<?> waiting;

            Checkpoint(MarketRecovery.Command command) { this.command = command; }

            private boolean ready(CompletableFuture<?> response) {
                if (response.isDone()) return true;
                if (waiting != response) {
                    waiting = response;
                    response.whenComplete((ignored, error) -> {
                        synchronized (KisMarketProvider.this) {
                            if (checkpoint == this && waiting == response) advance();
                        }
                    });
                }
                return false;
            }

            private void checkBook(Slot demand) {
                book = demand;
                validation = demand == null ? null
                        : Objects.requireNonNull(client.bookSnapshot(key.market(), appKey, secret, () -> access));
            }

            void advance() {
                if (!current() || recovery.state() != State.RECOVERING) {
                    checkpoint = null;
                    return;
                }
                try {
                    if (price == null) {
                        // Poll the shared token future without retaining disconnected slots on it.
                        if (access == null) access = token.get();
                        if (!access.isDone()) return;
                        access.getNow(null);
                        price = client.snapshot(key.market(), appKey, secret, () -> access);
                        if (!price.isCompletedExceptionally()) checkBook(matchingBook());
                    }
                    if (!ready(price)) return;
                    long volume = price.getNow(null);
                    // Coalesce demand changes while price is pending, then validate only the current book.
                    var demand = matchingBook();
                    if (book != demand) checkBook(demand);
                    if (validation != null) {
                        if (!ready(validation)) return;
                        validation.getNow(null);
                    }
                    checkpoint = null;
                    recovery.snapshot(command, volume);
                } catch (RuntimeException unavailable) {
                    checkpoint = null;
                    recovery.snapshotFailed(command);
                }
            }
        }

        public void trade(TradeTick tick) {
            if (!current()) return;
            var before = recovery.state();
            boolean accepted = recovery.trade(local, tick);
            if (recovery.state() == State.OBSERVING) charts.forget(key);
            if (accepted) {
                gapReported = false;
                var event = new MarketEvent.Trade(key, generation, clock.instant(), status(), tick);
                lastTradeAt = event.receivedAt();
                charts.trade(event);
                if (series != null) series.trade(event);
                publisher.publishEvent(event);
            } else if ((before == State.LIVE || before == State.STALE) && recovery.state() == State.RECOVERING)
                gap();
        }

        public void book(OrderBook book) {
            if (!current()) return;
            charts.expireWaiters(key, millis.getAsLong());
            // Expiry can release the last lease and retire this slot.
            if (!current() || !recovery.book(local, book)) return;
            twoSided = book.hasExecutableTop();
            var event = new MarketEvent.Book(key, generation, clock.instant(), status(), book);
            lastBookAt = event.receivedAt();
            charts.book(event);
            publisher.publishEvent(event);
        }

        public void ack(Channel c, boolean ok) { acknowledge(this, c, true, ok); }
        public void released(Channel c) { acknowledge(this, c, false, true); }
        public void pong(String payload) { throw new IllegalStateException("Unexpected heartbeat"); }
    }

    private void acknowledge(Slot slot, Channel channel, boolean registering, boolean ok) {
        if (pending == null || pending.slot != slot || slot.key.channel() != channel) return;
        // Check the shared registration deadline before an ACK switches to per-tab deadlines.
        // A retired slot must never expire a replacement on the same route.
        if (pending.register && channel == Channel.BOOK && slots.get(slot.route) == slot)
            charts.expireWaiters(slot.key, millis.getAsLong());
        if (!ok) {
            if (!pending.register) { disconnect(); return; }
            pending = null;
            queue.removeIf(r -> r.slot == slot);
            // A retired request can share its route and key with a new, still queued slot.
            if (slots.get(slot.route) != slot) return;
            if (slots.size() == 1) { disconnect(); return; }
            slot.retryAfter = millis.getAsLong() + 5000;
            slot.retry = true;
            charts.rejected(slot.key);
            return;
        }
        if (pending.register != registering) return;
        pending = null;
        slot.registered = registering;
        if (slot.current()) {
            if (channel == Channel.BOOK) charts.bookAcknowledged(slot.key);
            slot.poll();
        }
        if (queue.isEmpty()) failures = 0;
    }

    private final class Connection implements WebSocket.Listener, KisFrames.Receiver {
        private final StringBuilder incoming = new StringBuilder();
        private WebSocket socket;
        private String approval;
        private long lastFrame;

        void connect() {
            client.approval(appKey, secret).thenCompose(key -> {
                synchronized (KisMarketProvider.this) {
                    if (active != this) return CompletableFuture.completedFuture(null);
                    approval = key;
                    return client.connect(this);
                }
            }).whenComplete((ignored, err) -> { if (err != null) fail(approval == null ? "APPROVAL_FAILED" : "CONNECT_FAILED"); });
        }

        void send(Request r) {
            socket.sendText(KisFrames.subscription(approval, r.slot.route, r.register), true)
                    .whenComplete((ignored, err) -> { if (err != null) fail(); });
        }

        void sendExecutions(long now) {
            socket.sendText(executions.subscription(approval, now), true)
                    .whenComplete((ignored, err) -> { if (err != null) fail("SUBSCRIBE_SEND_FAILED"); });
        }

        public void executionAck(tools.jackson.databind.JsonNode ack) {
            if (executions != null) executions.ack(ack);
        }

        public void encrypted(String count, String payload) {
            if (executions != null) executions.receive(count, payload);
        }

        private void fail() { fail("TRANSPORT_FAILED"); }
        private void fail(String stage) {
            synchronized (KisMarketProvider.this) {
                if (active != this) return;
                if (executions != null) executions.failure(stage);
                disconnect();
            }
        }

        public void onOpen(WebSocket ws) {
            synchronized (KisMarketProvider.this) {
                if (active != this) { ws.abort(); return; }
                socket = ws;
                lastFrame = millis.getAsLong();
                ws.request(1);
            }
        }

        public CompletionStage<?> onText(WebSocket ws, CharSequence part, boolean last) {
            synchronized (KisMarketProvider.this) {
                if (active != this) return null;
                try {
                    if (incoming.length() + part.length() > 1_048_576) throw new IllegalArgumentException();
                    incoming.append(part);
                    if (last) {
                        lastFrame = millis.getAsLong();
                        KisFrames.routeMarkets(incoming.toString(), this, route -> {
                            if (pending != null && pending.slot.route.equals(route)) return pending.slot;
                            return slots.get(route);
                        });
                        incoming.setLength(0);
                    }
                    if (active == this) ws.request(1);
                } catch (RuntimeException e) { fail(); }
            }
            return null;
        }

        private void heartbeat() { lastFrame = millis.getAsLong(); slots.values().forEach(s -> s.recovery.heartbeat(s.local)); }
        public void pong(String payload) {
            socket.sendPong(ByteBuffer.wrap(payload.getBytes(StandardCharsets.UTF_8)))
                    .whenComplete((ignored, err) -> { if (err != null) fail(); });
            heartbeat();
        }
        public CompletionStage<?> onPing(WebSocket ws, ByteBuffer data) {
            synchronized (KisMarketProvider.this) {
                if (active == this) heartbeat();
                return WebSocket.Listener.super.onPing(ws, data);
            }
        }
        public void onError(WebSocket ws, Throwable error) { fail(); }
        public CompletionStage<?> onClose(WebSocket ws, int status, String reason) { fail("CLOSE_" + status); return null; }
        public void ack(Channel channel, boolean ok) {
            if (pending != null && !ok) acknowledge(pending.slot, channel, true, false);
        }
        public void trade(TradeTick tick) { throw new IllegalStateException("Missing route"); }
        public void book(OrderBook book) { throw new IllegalStateException("Missing route"); }
    }
}
