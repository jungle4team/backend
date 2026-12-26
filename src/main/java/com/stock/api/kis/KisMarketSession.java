package com.stock.api.kis;

import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.recovery.MarketRecovery.State;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.model.OrderBook;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.function.Consumer;

/** One account, symbol and trading day. Callbacks must return without blocking. */
public final class KisMarketSession implements AutoCloseable {
    public interface Events {
        default void subscribed(long generation, Channel channel, boolean accepted) {}
        default void failure(long generation, String stage) {}
        default void trade(long generation, TradeTick tick) {}
        default void book(long generation, OrderBook book) {}
    }

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("kis-feed-watchdog").factory());
    private final HttpClient http;
    private final URI endpoint;
    private final String symbol;
    private final Supplier<CompletableFuture<String>> approval;
    private final Supplier<CompletableFuture<Long>> snapshot;
    private final MarketRecovery recovery;
    private final Events events;
    private final Consumer<KisMarketSession> release;
    private Connection active;
    private String key;
    private long issuedAt;

    KisMarketSession(HttpClient http, URI endpoint, String symbol,
            Supplier<CompletableFuture<String>> approval, MarketRecovery recovery,
            Supplier<CompletableFuture<Long>> snapshot, Events events,
            Consumer<KisMarketSession> release) {
        if (!StockSymbol.valid(symbol)) throw new IllegalArgumentException("Invalid symbol");
        this.release = release;
        this.http = http;
        this.endpoint = endpoint;
        this.symbol = symbol;
        this.approval = approval;
        this.recovery = recovery;
        this.snapshot = Objects.requireNonNull(snapshot);
        this.events = Objects.requireNonNull(events);
        timer.scheduleWithFixedDelay(this::tick, 0, 100, TimeUnit.MILLISECONDS);
    }

    public MarketRecovery.Status status() { return recovery.status(); }

    public State state() { return recovery.state(); }

    boolean isCurrent(long generation) { return recovery.isCurrent(generation); }

    boolean canEvaluate(long generation) { return recovery.canEvaluate(generation); }

    public synchronized void reconnect() {
        if (active != null) recovery.disconnected(active.id);
    }

    private synchronized void tick() {
        try {
            for (var cmd = recovery.poll(); cmd != null; cmd = recovery.poll()) {
                switch (cmd.action()) {
                    case CLOSE -> detach();
                    case CONNECT_AND_SUBSCRIBE -> {
                        active = new Connection(cmd.generation());
                        active.connect();
                    }
                    case FETCH_SNAPSHOT -> active.refresh(cmd);
                }
            }
        } catch (RuntimeException e) {
            if (active != null) active.fail("dispatch");
        }
    }

    private void detach() {
        Connection old = active;
        active = null;
        if (old != null && old.socket != null) old.socket.abort();
    }

    @Override public synchronized void close() {
        if (timer.isShutdown()) return;
        recovery.stop();
        timer.shutdownNow();
        detach();
        key = null;
        release.accept(this);
    }

    private final class Connection implements WebSocket.Listener, KisFrames.Receiver {
        private final long id;
        private final StringBuilder incoming = new StringBuilder();
        private WebSocket socket;

        Connection(long id) { this.id = id; }

        private void fail(String stage) {
            synchronized (KisMarketSession.this) {
                if (active != this) return;
                recovery.disconnected(id);
                events.failure(id, stage);
            }
        }

        private void connect() {
            boolean cached = key != null && System.nanoTime() - issuedAt < TimeUnit.HOURS.toNanos(12);
            var token = cached ? CompletableFuture.completedFuture(key) : approval.get();
            token.whenComplete((value, error) -> {
                synchronized (KisMarketSession.this) {
                    if (active != this || recovery.state() != State.SUBSCRIBING) return;
                    if (error != null) { fail("approval"); return; }
                    key = value;
                    if (!cached) issuedAt = System.nanoTime();
                    http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                            .buildAsync(endpoint, this).whenComplete((ws, err) -> {
                                if (err != null) fail("handshake");
                            });
                }
            });
        }

        private void refresh(MarketRecovery.Command cmd) {
            snapshot.get().whenComplete((volume, error) -> {
                synchronized (KisMarketSession.this) {
                    if (active != this) return;
                    if (error != null || volume == null) {
                        if (recovery.snapshotFailed(cmd)) events.failure(id, "snapshot");
                        return;
                    }
                    recovery.snapshot(cmd, volume);
                }
            });
        }

        @Override public void onOpen(WebSocket ws) {
            synchronized (KisMarketSession.this) {
                if (active != this || recovery.state() != State.SUBSCRIBING) { ws.abort(); return; }
                socket = ws;
                recovery.opened(id);
                ws.request(1);
                ws.sendText(KisFrames.subscription(key, symbol, Channel.TRADE), true)
                        .thenComposeAsync(sent -> {
                            synchronized (KisMarketSession.this) {
                                if (active != this || recovery.state() != State.SUBSCRIBING)
                                    return CompletableFuture.completedFuture(sent);
                                return sent.sendText(KisFrames.subscription(key, symbol, Channel.BOOK), true);
                            }
                        }, CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS))
                        .whenComplete((sent, err) -> { if (err != null) fail("subscribe"); });
            }
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence part, boolean last) {
            synchronized (KisMarketSession.this) {
                if (active != this) return null;
                try {
                    if (incoming.length() + part.length() > 1024 * 1024)
                        throw new IllegalArgumentException("Oversized frame");
                    incoming.append(part);
                    if (last) {
                        KisFrames.read(incoming.toString(), symbol, this);
                        incoming.setLength(0);
                    }
                    ws.request(1);
                } catch (RuntimeException e) {
                    fail("frame");
                }
            }
            return null;
        }

        @Override public void pong(String payload) {
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            socket.sendPong(ByteBuffer.wrap(bytes)).whenComplete((sent, error) -> {
                if (error != null) fail("pong");
                else recovery.heartbeat(id);
            });
        }

        @Override public CompletionStage<?> onPing(WebSocket ws, ByteBuffer data) {
            recovery.heartbeat(id);
            return WebSocket.Listener.super.onPing(ws, data);
        }

        @Override public void ack(Channel channel, boolean success) {
            if (recovery.state() != State.SUBSCRIBING) return;
            if (!success) key = null;
            recovery.subscribed(id, channel, success);
            events.subscribed(id, channel, success);
        }

        @Override public void trade(TradeTick tick) {
            if (recovery.trade(id, tick)) events.trade(id, tick);
        }

        @Override public void book(OrderBook book) {
            if (recovery.book(id, book)) events.book(id, book);
        }

        @Override public void onError(WebSocket ws, Throwable error) { fail("socket"); }
        @Override public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            fail("close-" + status);
            return null;
        }
    }
}
