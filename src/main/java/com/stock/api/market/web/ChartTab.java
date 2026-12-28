package com.stock.api.market.web;

import com.stock.api.kis.KisChartSubscription;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.recovery.MarketRecovery.Freshness;
import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import com.stock.api.market.subscription.MarketGap;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalTime;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One serial writer per tab. Selection identity also separates A -> B -> A and re-entry. */
final class ChartTab {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private record Selection(long revision, MarketKey market) {}
    private record State(KisChartSubscription.BookState book, Freshness trade,
                         Instant lastTradeReceivedAt, Instant lastBookReceivedAt) {}
    @FunctionalInterface private interface Task { void run() throws IOException; }

    private final WebSocketSession socket;
    private final MarketAccess.Scope scope;
    private final Consumer<ChartTab> remove;
    private final ArrayBlockingQueue<Task> pending = new ArrayBlockingQueue<>(512);
    private final Thread writer = Thread.ofVirtual().unstarted(this::run);
    private volatile Selection selected;
    private final CountDownLatch closing = new CountDownLatch(1);
    private volatile CloseStatus reason;
    private volatile long writeStarted;
    private volatile KisChartSubscription chart;
    // Keep at most one running lookup and the newest selection waiting behind it.
    private final ThreadPoolExecutor lookups = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), Thread.ofVirtual().factory());
    private Future<?> history;
    private long revision;
    private MarketEvent.Trade lastTrade;
    private MarketEvent.Book lastBook;
    private Instant lastBookReceivedAt;
    private State state;
    private boolean recovering;

    ChartTab(WebSocketSession socket, MarketAccess.Scope scope, Consumer<ChartTab> remove) {
        this.socket = socket;
        this.scope = scope;
        this.remove = remove;
    }

    void start() {
        Thread.startVirtualThread(this::supervise);
        writer.start();
    }

    synchronized void stop(CloseStatus status) {
        if (reason != null) return;
        reason = status;
        closing.countDown();
    }

    // A blocking send can ignore interruption. Revoke the leases independently of the writer.
    private void supervise() {
        try {
            while (!closing.await(1, TimeUnit.SECONDS)) {
                if (!authorized()) break;
                long started = writeStarted;
                if (!socket.isOpen() || (started != 0 && System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(10)))
                    stop(CloseStatus.SERVER_ERROR);
            }
        } catch (InterruptedException | RuntimeException failure) {
            stop(CloseStatus.SERVER_ERROR);
        } finally {
            remove.accept(this);
            writer.interrupt();
            pending.clear();
            lookups.shutdownNow();
            var current = chart;
            try {
                if (current != null) current.close();
            } finally {
                try {
                    if (socket.isOpen()) socket.close(reason);
                } catch (IOException ignored) { }
            }
        }
    }

    private boolean authorized() {
        if (reason != null) return false;
        try {
            if (scope.authorized().getAsBoolean()) return reason == null;
        } catch (RuntimeException unavailable) {
            stop(CloseStatus.SERVER_ERROR);
            return false;
        }
        stop(CloseStatus.POLICY_VIOLATION);
        return false;
    }

    private void enqueue(Task task) {
        if (reason == null && !pending.offer(task)) stop(CloseStatus.SERVER_ERROR);
    }

    void command(String payload) { enqueue(() -> handle(payload)); }

    void offer(SubscriptionKey key, Object event) {
        var target = selected;
        if (target == null || key.accountId() != scope.accountId() || key.source() != scope.source()
                || !target.market().equals(key.market())) return;
        enqueue(() -> {
            if (target != selected) return;
            if (event instanceof MarketEvent.Trade trade && chart.accepts(trade)) {
                lastTrade = trade;
                recovering = false;
                send("trade", Map.of("receivedAt", trade.receivedAt(), "status", trade.status(),
                        "freshness", freshness(), "tick", trade.tick()));
            } else if (event instanceof MarketGap gap
                    && (lastTrade == null || gap.generation() >= lastTrade.generation())) {
                recovering = true;
                send("gap", Map.of("detectedAt", gap.detectedAt()));
            }
            refresh();
        });
    }

    private void run() {
        try {
            send("connected", Map.of());
            while (reason == null && socket.isOpen()) {
                var task = pending.poll(1, TimeUnit.SECONDS);
                if (!authorized()) break;
                if (task != null) task.run();
                else if (selected != null) refresh();
            }
        } catch (InterruptedException | IOException | RuntimeException ignored) {
            // Never expose provider exceptions or credentials to the client.
        } finally {
            stop(CloseStatus.SERVER_ERROR);
        }
    }

    private void handle(String payload) throws IOException {
        try {
            var request = JSON.readTree(payload);
            String type = request.path("type").asString("");
            if ("subscribe".equals(type) && request.size() == 3 && request.path("symbol").isString()
                    && request.path("venue").isString()) {
                var market = new MarketKey(request.get("symbol").asString(),
                        MarketKey.Venue.valueOf(request.get("venue").asString()), scope.tradingDay());
                subscribe(market);
            } else if ("unsubscribe".equals(type) && request.size() == 1) {
                release();
                revision++;
                send("unsubscribed", Map.of());
            } else if ("history".equals(type) && request.size() == 2 && request.path("before").isString()
                    && selected != null && request.get("before").asString().matches("([01]\\d|2[0-3]):[0-5]\\d")) {
                load(Optional.of(LocalTime.parse(request.get("before").asString())));
            } else {
                error("INVALID_REQUEST");
            }
        } catch (JacksonException | IllegalArgumentException ex) {
            error("INVALID_REQUEST");
        }
    }

    private void subscribe(MarketKey market) throws IOException {
        boolean reuse = selected != null && selected.market().symbol().equals(market.symbol());
        if (reuse) cancelHistory();
        else release();
        if (!authorized()) return;
        selected = new Selection(++revision, market);
        state = null;
        lastBook = null;
        lastBookReceivedAt = null;
        lastTrade = null;
        recovering = false;
        try {
            if (reuse) chart.select(market.venue());
            else chart = scope.openChart().apply(market);
        } catch (RuntimeException unavailable) {
            release();
            error("SUBSCRIPTION_UNAVAILABLE");
            return;
        }
        // A close may have completed while openChart was still obtaining the leases.
        if (reason != null) {
            release();
            return;
        }
        send("subscribed", Map.of());
        refresh();
        load(Optional.empty());
    }

    private void load(Optional<LocalTime> before) throws IOException {
        if (history != null) {
            error("HISTORY_BUSY");
            return;
        }
        var target = selected;
        history = lookups.submit(() -> {
            if (target != selected || !authorized()) return;
            try {
                var rows = scope.history().before(target.market(), before, 200);
                if (rows.size() > 200 || rows.stream().anyMatch(row -> !target.market().equals(row.market())))
                    throw new IllegalStateException();
                enqueue(() -> {
                    if (selected != target) return;
                    history = null;
                    send("history", Map.of("candles", rows));
                });
            } catch (RuntimeException failure) {
                enqueue(() -> {
                    if (selected != target) return;
                    history = null;
                    error("HISTORY_UNAVAILABLE");
                });
            }
        });
    }

    private Freshness freshness() {
        if (recovering) return Freshness.RECOVERING;
        if (lastTrade == null) return Freshness.UNAVAILABLE;
        if (!chart.accepts(lastTrade)) return Freshness.RECOVERING;
        var now = scope.marketClock().instant();
        var tradedAt = lastTrade.tick().date().atTime(lastTrade.tick().time()).atZone(MarketDataProvider.KST).toInstant();
        if (tradedAt.isAfter(lastTrade.receivedAt()) || lastTrade.receivedAt().isAfter(now)
                || !now.isBefore(tradedAt.plusMillis(scope.channelMs()))) return Freshness.STALE;
        return lastTrade.status().freshness();
    }

    private void refresh() throws IOException {
        var view = chart.view();
        var book = view.book().filter(event -> event.key().market().equals(selected.market())
                && event.key().accountId() == scope.accountId() && event.source() == scope.source()).orElse(null);
        // Keep the last displayed receipt through a gap, but don't send an extra status on every tick.
        if (book != null) lastBookReceivedAt = book.receivedAt();
        var trade = freshness();
        if (state == null || view.state() != state.book() || trade != state.trade()) {
            state = new State(view.state(), trade, lastTrade == null ? null : lastTrade.receivedAt(), lastBookReceivedAt);
            send("status", state);
        }
        if (book != null && book != lastBook) {
            send("book", Map.of("receivedAt", book.receivedAt(), "status", book.status(), "book", book.book()));
        }
        lastBook = book;
    }

    private void cancelHistory() {
        if (history != null) {
            history.cancel(true);
            lookups.purge();
            history = null;
        }
    }

    private void release() {
        selected = null;
        cancelHistory();
        if (chart != null) chart.close();
        chart = null;
    }

    private void error(String code) throws IOException { send("error", Map.of("code", code)); }

    private void send(String type, Object data) throws IOException {
        var frame = JSON.createObjectNode().put("type", type).put("revision", revision)
                .put("source", scope.source().name()).put("tradingDay", scope.tradingDay().toString());
        if (selected != null) frame.set("market", JSON.valueToTree(selected.market()));
        frame.set("data", JSON.valueToTree(data));
        var message = new TextMessage(JSON.writeValueAsString(frame));
        if (!authorized()) throw new IOException("Session closed");
        writeStarted = System.nanoTime();
        try {
            socket.sendMessage(message);
        } finally {
            writeStarted = 0;
        }
    }
}
