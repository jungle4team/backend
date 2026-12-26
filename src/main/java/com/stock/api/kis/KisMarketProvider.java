package com.stock.api.kis;

import com.stock.api.market.model.*;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.recovery.MarketRecovery.*;
import com.stock.api.market.stream.*;
import com.stock.api.market.subscription.MarketGap;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.context.ApplicationEventPublisher;

/** One authenticated domestic market feed. All socket callbacks and subscription mutations share one monitor. */
public final class KisMarketProvider implements MarketDataProvider {
    private final KisMarketClient client;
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
    private final Set<KisChartSubscription> charts = new HashSet<>();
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
        retryAt = sendAt = millis.getAsLong();
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("kis-account").factory());
        client.track(this);
        if (scheduled) timer.scheduleWithFixedDelay(this::tick, 0, 50, TimeUnit.MILLISECONDS);
    }

    @Override public Source source() { return Source.LIVE; }
    @Override public Clock clock() { return clock; }
    long accountId() { return accountId; }

    public static final class CapacityExceeded extends IllegalStateException {
        private CapacityExceeded() { super("Insufficient subscription capacity"); }
    }

    /** Hold the three trade feeds for the tab lifetime. Only the displayed book changes. */
    public synchronized KisChartSubscription openChart(MarketKey initial) {
        var chart = new KisChartSubscription(this, initial);
        charts.add(chart);
        return chart;
    }

    void removeChart(KisChartSubscription chart) { charts.remove(chart); }
    long bookDeadline() { return millis.getAsLong() + policy.responseMs(); }

    Optional<MarketEvent.Book> latestBook(Lease lease) {
        var market = lease.key().market();
        var slot = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.BOOK));
        if (slot == null || slot.book == null || !slot.twoSided || !lease.isCurrent(slot.book.generation())
                || slot.recovery.status().freshness() != Freshness.FRESH)
            return Optional.empty();
        var quotedAt = market.tradingDay().atTime(slot.book.book().time()).atZone(KST).toInstant();
        var age = Duration.between(quotedAt, clock.instant());
        if (quotedAt.isAfter(slot.book.receivedAt()) || age.isNegative() || age.toMillis() >= policy.channelMs())
            return Optional.empty();
        return Optional.of(slot.book);
    }

    @Override public synchronized Lease acquire(SubscriptionKey key) {
        if (closed) throw new IllegalStateException("Closed provider");
        var market = key.market();
        if (key.source() != source() || accountId != key.accountId()
                || !LocalDate.now(clock).equals(market.tradingDay()))
            throw new IllegalArgumentException("Unsupported live subscription");
        var route = new KisFrames.Route(market.symbol(), market.venue(), key.channel());
        var owned = slots.computeIfAbsent(route, r -> {
            if (slots.size() >= capacity) throw new CapacityExceeded();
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
                    owned.recovery.stop();
                    if (slots.isEmpty()) detach();
                    else if (active != null) {
                        queue.removeIf(r -> r.slot == owned);
                        if (owned.registered || pending != null && pending.slot == owned && pending.register)
                            queue.addFirst(new Request(owned, false));
                    }
                }
            }
        };
    }

    private boolean eligible(MarketKey market) {
        if (market.venue() != MarketKey.Venue.KRX) return false;
        var trades = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.TRADE));
        var books = slots.get(new KisFrames.Route(market.symbol(), market.venue(), Channel.BOOK));
        return trades != null && books != null && trades.regular() && books.regular() && books.twoSided
                && millis.getAsLong() - Math.max(trades.updated, books.updated) < policy.quietMs();
    }

    synchronized void tick() {
        if (closed || slots.isEmpty()) return;
        long now = millis.getAsLong();
        try {
            for (var chart : charts) chart.expire(now);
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
            if ((pending != null || active.socket == null) && now >= deadline) { disconnect(); return; }
            if (active.socket == null) return;
            if (now - active.lastFrame >= policy.silenceMs()) { disconnect(); return; }
            if (pending == null && !queue.isEmpty() && now >= sendAt) {
                pending = queue.removeFirst();
                deadline = now + policy.responseMs();
                sendAt = now + 350;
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
        pending = null;
        queue.clear();
        if (old != null && old.socket != null) old.socket.abort();
    }

    private void disconnect() {
        if (active == null) return;
        detach();
        retryAt = millis.getAsLong() + Math.min(30_000L, 1000L << Math.min(failures, 5));
        failures = Math.min(5, failures + 1);
        for (var slot : List.copyOf(slots.values())) {
            slot.registered = slot.retry = false;
            slot.recovery.disconnected(slot.local);
            slot.gap();
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        timer.shutdownNow();
        List.copyOf(charts).forEach(KisChartSubscription::close);
        detach();
        slots.values().forEach(s -> s.recovery.stop());
        slots.clear();
        client.release(this);
    }

    private final class Slot implements KisFrames.Receiver {
        final KisFrames.Route route;
        final SubscriptionKey key;
        final MarketRecovery recovery;
        MarketEvent.Book book;
        long local, generation, updated, retryAfter;
        int users;
        boolean gapReported, registered, retry, twoSided;

        Slot(KisFrames.Route route, SubscriptionKey key) {
            this.route = route;
            this.key = key;
            recovery = new MarketRecovery(policy, millis, key.market().tradingDay(), key.channel());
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
            publisher.publishEvent(new MarketGap(key, generation, clock.instant()));
        }

        void poll() {
            for (var cmd = recovery.poll(); cmd != null; cmd = recovery.poll()) {
                switch (cmd.action()) {
                    case CLOSE -> gap();
                    case CONNECT_AND_SUBSCRIBE -> {
                        local = cmd.generation();
                        generation = ++sequence;
                        recovery.opened(local);
                        recovery.subscribed(local, key.channel(), true);
                    }
                    case FETCH_SNAPSHOT -> refresh(cmd);
                }
            }
        }

        void refresh(MarketRecovery.Command cmd) {
            var owner = active;
            CompletableFuture<Long> snapshot;
            try {
                snapshot = Objects.requireNonNull(client.snapshot(key.market(), appKey, secret, token));
            } catch (RuntimeException unavailable) {
                recovery.snapshotFailed(cmd);
                return;
            }
            snapshot.whenComplete((volume, err) -> {
                synchronized (KisMarketProvider.this) {
                    if (active != owner || !current()) return;
                    if (err != null || volume == null) recovery.snapshotFailed(cmd);
                    else recovery.snapshot(cmd, volume);
                }
            });
        }

        public void trade(TradeTick tick) {
            if (!current() || tick.price() <= 0 || tick.quantity() <= 0 || tick.cumulativeVolume() < tick.quantity())
                return;
            var before = recovery.state();
            if (recovery.trade(local, tick)) {
                gapReported = false;
                updated = millis.getAsLong();
                publisher.publishEvent(new MarketEvent.Trade(key, generation, clock.instant(), status(), tick));
            } else if ((before == State.LIVE || before == State.STALE) && recovery.state() == State.RECOVERING)
                gap();
        }

        public void book(OrderBook book) {
            if (!current() || !recovery.book(local, book)) return;
            updated = millis.getAsLong();
            twoSided = book.hasBothSides() && book.asks().getFirst().price() > book.bids().getFirst().price()
                    && book.asks().getFirst().quantity() > 0 && book.bids().getFirst().quantity() > 0;
            this.book = new MarketEvent.Book(key, generation, clock.instant(), status(), book);
            for (var chart : charts) chart.onBook(key);
            publisher.publishEvent(this.book);
        }

        public void ack(Channel c, boolean ok) { acknowledge(this, c, true, ok); }
        public void released(Channel c) { acknowledge(this, c, false, true); }
        public void pong(String payload) { throw new IllegalStateException("Unexpected heartbeat"); }
    }

    private void acknowledge(Slot slot, Channel channel, boolean registering, boolean ok) {
        if (pending == null || pending.slot != slot || slot.key.channel() != channel) return;
        if (!ok) {
            if (!pending.register || slots.size() == 1) { disconnect(); return; }
            pending = null;
            queue.removeIf(r -> r.slot == slot);
            slot.retryAfter = millis.getAsLong() + 5000;
            slot.retry = true;
            for (var chart : charts) chart.rejected(slot.key);
            return;
        }
        if (pending.register != registering) return;
        pending = null;
        slot.registered = registering;
        if (slot.current()) slot.poll();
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
            }).whenComplete((ignored, err) -> { if (err != null) fail(); });
        }

        void send(Request r) {
            socket.sendText(KisFrames.subscription(approval, r.slot.route, r.register), true)
                    .whenComplete((ignored, err) -> { if (err != null) fail(); });
        }

        private void fail() {
            synchronized (KisMarketProvider.this) { if (active == this) disconnect(); }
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
        public CompletionStage<?> onClose(WebSocket ws, int status, String reason) { fail(); return null; }
        public void ack(Channel channel, boolean ok) {
            if (pending != null && !ok) acknowledge(pending.slot, channel, true, false);
        }
        public void trade(TradeTick tick) { throw new IllegalStateException("Missing route"); }
        public void book(OrderBook book) { throw new IllegalStateException("Missing route"); }
    }
}
