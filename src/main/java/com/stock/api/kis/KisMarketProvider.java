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
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.context.ApplicationEventPublisher;

/** One authenticated KRX feed. All socket callbacks and subscription mutations share one monitor. */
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
    private final Map<String, Slot> slots = new LinkedHashMap<>();
    private final Deque<Request> queue = new ArrayDeque<>();
    private record Request(Slot slot, Channel channel, boolean register) {}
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

    /** Capacity counts channels. The KRX recovery policy requires two upstream channels per symbol. */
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
        if (accountId <= 0 || capacity < 2 || appKey.isBlank() || secret.isBlank())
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

    @Override public synchronized Lease acquire(SubscriptionKey key) {
        if (closed) throw new IllegalStateException("Closed provider");
        var market = key.market();
        if (key.source() != source() || accountId != key.accountId() || market.venue() != MarketKey.Venue.KRX
                || !LocalDate.now(clock).equals(market.tradingDay()))
            throw new IllegalArgumentException("Unsupported live subscription");
        var owned = slots.computeIfAbsent(market.symbol(), symbol -> {
            if (slots.size() >= capacity / 2) throw new IllegalStateException("Insufficient KRX channel capacity");
            var slot = new Slot(market);
            if (active != null) enqueue(slot, true);
            return slot;
        });
        if (!owned.market.equals(market)) throw new IllegalStateException("Previous trading day still active");
        owned.users.merge(key.channel(), 1, Integer::sum);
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
                    return isCurrent(generation) && owned.recovery.canEvaluate(owned.local);
                }
            }
            public void close() {
                synchronized (KisMarketProvider.this) {
                    if (released || closed) return;
                    released = true;
                    owned.users.computeIfPresent(key.channel(), (k, n) -> n == 1 ? null : n - 1);
                    if (!owned.users.isEmpty()) return;
                    slots.remove(market.symbol(), owned);
                    owned.recovery.stop();
                    if (slots.isEmpty()) detach();
                    else if (active != null) {
                        queue.removeIf(r -> r.slot == owned);
                        for (var c : Channel.values()) {
                            if (owned.registered.contains(c) || pending != null && pending.slot == owned
                                    && pending.channel == c && pending.register)
                                queue.addFirst(new Request(owned, c, false));
                        }
                    }
                }
            }
        };
    }

    private void enqueue(Slot slot, boolean register) {
        for (var c : Channel.values()) queue.addLast(new Request(slot, c, register));
    }

    synchronized void tick() {
        if (closed || slots.isEmpty()) return;
        long now = millis.getAsLong();
        try {
            if (active == null) {
                if (now < retryAt) return;
                active = new Connection();
                deadline = now + policy.responseMs();
                slots.values().forEach(slot -> enqueue(slot, true));
                active.connect();
                return;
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
                if (slot.registered.size() == 2 && slot.current()) slot.poll();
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
            slot.registered.clear();
            slot.recovery.disconnected(slot.local);
            slot.gap();
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        timer.shutdownNow();
        detach();
        slots.values().forEach(s -> s.recovery.stop());
        slots.clear();
        client.release(this);
    }

    private final class Slot implements KisFrames.Receiver {
        final MarketKey market;
        final EnumMap<Channel, Integer> users = new EnumMap<>(Channel.class);
        final EnumSet<Channel> registered = EnumSet.noneOf(Channel.class);
        final MarketRecovery recovery;
        final KisMarketEvents events;
        long local, generation;
        boolean gapReported;

        Slot(MarketKey market) {
            this.market = market;
            recovery = new MarketRecovery(policy, millis, market.tradingDay());
            events = new KisMarketEvents(accountId, market, recovery, clock, publisher);
        }

        boolean current() {
            return active != null && slots.get(market.symbol()) == this
                    && market.tradingDay().equals(LocalDate.now(clock));
        }

        void gap() {
            if (generation == 0 || gapReported || !users.containsKey(Channel.TRADE)) return;
            gapReported = true;
            publisher.publishEvent(new MarketGap(new SubscriptionKey(accountId, market, Channel.TRADE),
                    generation, clock.instant()));
        }

        void poll() {
            for (var cmd = recovery.poll(); cmd != null; cmd = recovery.poll()) {
                switch (cmd.action()) {
                    case CLOSE -> gap();
                    case CONNECT_AND_SUBSCRIBE -> {
                        local = cmd.generation();
                        generation = ++sequence;
                        recovery.opened(local);
                        for (var c : registered) recovery.subscribed(local, c, true);
                    }
                    case FETCH_SNAPSHOT -> refresh(cmd);
                }
            }
        }

        void refresh(MarketRecovery.Command cmd) {
            var owner = active;
            client.snapshot(market, appKey, secret, token).whenComplete((volume, err) -> {
                synchronized (KisMarketProvider.this) {
                    if (active != owner || !current()) return;
                    if (err != null || volume == null) recovery.snapshotFailed(cmd);
                    else recovery.snapshot(cmd, volume);
                }
            });
        }

        public void trade(TradeTick tick) {
            if (!current() || users.isEmpty()) return;
            var before = recovery.state();
            if (recovery.trade(local, tick)) {
                gapReported = false;
                if (users.containsKey(Channel.TRADE)) events.trade(generation, tick);
            } else if (before == State.LIVE && recovery.state() == State.RECOVERING) gap();
        }

        public void book(OrderBook book) {
            if (current() && recovery.book(local, book) && users.containsKey(Channel.BOOK))
                events.book(generation, book);
        }

        public void ack(Channel c, boolean ok) { acknowledge(this, c, true, ok); }
        public void released(Channel c) { acknowledge(this, c, false, true); }
        public void pong(String payload) { throw new IllegalStateException("Unexpected heartbeat"); }
    }

    private void acknowledge(Slot slot, Channel channel, boolean registering, boolean ok) {
        if (pending == null || pending.slot != slot || pending.channel != channel) return;
        if (!ok) { disconnect(); return; }
        if (pending.register != registering) return;
        pending = null;
        if (registering) slot.registered.add(channel);
        else slot.registered.remove(channel);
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
            socket.sendText(KisFrames.subscription(approval, r.slot.market.symbol(), r.channel, r.register), true)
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
                        KisFrames.route(incoming.toString(), this, symbol -> {
                            if (pending != null && pending.slot.market.symbol().equals(symbol)) return pending.slot;
                            return slots.get(symbol);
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
        public void ack(Channel channel, boolean ok) { if (!ok) fail(); }
        public void trade(TradeTick tick) { throw new IllegalStateException("Missing route"); }
        public void book(OrderBook book) { throw new IllegalStateException("Missing route"); }
    }
}
