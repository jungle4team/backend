package com.stock.api.kis;

import com.stock.api.market.model.*;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.*;
import com.stock.api.market.stream.*;
import com.stock.api.market.subscription.MarketGap;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.ObjectMapper;
import static org.mockito.Mockito.*;

/** Direct, read-only live check. The application is not started and has no order or account listeners. */
public final class DirectFeed {
    static final ObjectMapper JSON = new ObjectMapper();
    static final ZoneId KST = MarketDataProvider.KST;
    static final Policy POLICY = new Policy(5000, 10000, 90000, 12000);
    final MarketKey market;
    final boolean regular;
    final AtomicInteger connections = new AtomicInteger(), snapshots = new AtomicInteger();
    volatile WebSocket socket;
    volatile int attempts;
    KisMarketProvider feed;
    MarketSubscriptions.Lease trades, books;
    Sample current = new Sample();
    Sample before;
    boolean closing, blocked, invalid;
    int unexpectedGaps, baselineSnapshots;
    long baselineVolume;
    long closeNanos;

    static final class Sample {
        long tradeGen, bookGen, ticks, quotes, first, firstQty, last;
        Instant tradeAt, bookAt;
        Map<String,Object> summary() {
            return Map.of("tradeGen", tradeGen, "bookGen", bookGen, "ticks", ticks, "books", quotes,
                          "firstVolume", first, "lastVolume", last);
        }
    }

    DirectFeed(MarketKey market) {
        this.market = market;
        regular = market.venue() == Venue.KRX;
    }

    static void log(String name, Object data) {
        System.out.println(JSON.writeValueAsString(Map.of("at", ZonedDateTime.now(KST).toString(),
                "event", name, "data", data)));
    }

    // Both interception points call the real Java client. Keep only the actual socket
    // for a normal close handshake and a count of completed REST checkpoints.
    @SuppressWarnings("unchecked")
    void observeClient(KisMarketClient client) {
        doAnswer(call -> {
            attempts++;
            var connection = (CompletableFuture<WebSocket>) call.callRealMethod();
            return connection.thenApply(ws -> {
                socket = ws;
                log("socket", connections.incrementAndGet());
                return ws;
            });
        }).when(client).connect(any());
        doAnswer(call -> {
            var check = (CompletableFuture<Long>) call.callRealMethod();
            return check.thenApply(volume -> {
                log("rest", Map.of("count", snapshots.incrementAndGet(), "volume", volume));
                return volume;
            });
        }).when(client).snapshot(any(), any(), any(), any());
    }

    void attach(KisMarketClient client, String key, String secret, String token, Clock clock) {
        feed = new KisMarketProvider(client, 1L, key, secret, POLICY,
                () -> CompletableFuture.completedFuture(token), this::event, 2,
                clock, () -> System.nanoTime()/1_000_000, true);
        synchronized (feed) {
            trades = feed.acquire(new SubscriptionKey(1L, market, Channel.TRADE));
            books = feed.acquire(new SubscriptionKey(1L, market, Channel.BOOK));
        }
    }

    boolean recent(Instant at, Instant now) {
        return at != null && !at.isAfter(now) && Duration.between(at, now).toMillis() < POLICY.channelMs();
    }

    // A publishes under its own monitor, also held by the sampling loop below.
    void event(Object message) {
        if (message instanceof MarketGap gap && gap.trades().equals(trades.key())) {
            if (closing && !blocked && !trades.isCurrent(before.tradeGen) && !books.isCurrent(before.bookGen)) {
                blocked = !trades.canEvaluate(before.tradeGen) && !books.canEvaluate(before.bookGen);
                if (!blocked) invalid = true;
                current = new Sample();
                log("disconnected", Map.of("blocked",blocked,"previous",before.summary()));
            } else unexpectedGaps++;
            return;
        }
        if (!(message instanceof MarketEvent e) || !market.equals(e.key().market())) return;
        if (closing && !blocked) return;
        if ((!regular && e.status().canEvaluate()) || (blocked &&
                (trades.canEvaluate(before.tradeGen) || books.canEvaluate(before.bookGen)))) invalid = true;
        if (e.status().freshness() != Freshness.FRESH) return;
        if (regular && e.status().phase() != MarketPhase.REGULAR) return;
        if (e instanceof MarketEvent.Trade t && trades.isCurrent(t.generation())) {
            var tick = t.tick();
            Instant at = market.tradingDay().atTime(tick.time()).atZone(KST).toInstant();
            if (!recent(at, e.receivedAt()) || tick.quantity() <= 0 || tick.price() <= 0) return;
            if (current.tradeGen != t.generation()) {
                current.tradeGen = t.generation();
                current.first = tick.cumulativeVolume();
                current.firstQty = tick.quantity();
                current.ticks = current.last = 0;
            }
            if (tick.cumulativeVolume() <= current.last) return;
            current.tradeAt = at;
            current.ticks++;
            current.last = tick.cumulativeVolume();
        } else if (e instanceof MarketEvent.Book b && books.isCurrent(b.generation())) {
            var book = b.book();
            Instant at = market.tradingDay().atTime(book.time()).atZone(KST).toInstant();
            var ask = book.asks().getFirst();
            var bid = book.bids().getFirst();
            if (!recent(at, e.receivedAt()) || !book.hasBothSides() || ask.price() <= bid.price()
                    || Math.min(ask.quantity(), bid.quantity()) <= 0) return;
            if (current.bookGen != b.generation()) current.quotes = 0;
            current.bookGen = b.generation();
            current.bookAt = at;
            current.quotes++;
        }
    }

    boolean ready() {
        var s = current;
        Instant now = feed.clock().instant();
        return s.ticks >= 2 && s.quotes >= 2 && recent(s.tradeAt,now) && recent(s.bookAt,now)
                && trades.isCurrent(s.tradeGen) && books.isCurrent(s.bookGen)
                && trades.canEvaluate(s.tradeGen) == regular && books.canEvaluate(s.bookGen) == regular
                && (!regular || snapshots.get() > baselineSnapshots);
    }

    boolean verify(Duration timeout) throws Exception {
        long deadline = System.nanoTime()+timeout.toNanos();
        while (System.nanoTime() < deadline && attempts <= 4) {
            synchronized (feed) {
                if (invalid) return false;
                if (!closing && ready() && socket != null && connections.get() == 1) {
                    before = current;
                    closing = true;
                    baselineVolume = before.last;
                    baselineSnapshots = snapshots.get();
                    log("before", Map.of("sample",before.summary(), "canEvaluate",trades.canEvaluate(before.tradeGen)));
                    closeNanos = System.nanoTime();
                    socket.sendClose(WebSocket.NORMAL_CLOSURE, "quote-test").orTimeout(5,TimeUnit.SECONDS);
                } else if (blocked && connections.get() >= 2 && ready()
                        && current.tradeGen != before.tradeGen && current.bookGen != before.bookGen
                        && current.last > baselineVolume
                        && !trades.isCurrent(before.tradeGen) && !books.isCurrent(before.bookGen)) {
                    log("after", Map.of("sample",current.summary(),"canEvaluate",trades.canEvaluate(current.tradeGen),
                            "resumeMs",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-closeNanos),
                            "volumeChange",current.last-baselineVolume,
                            "unobservedVolume",current.first-current.firstQty-baselineVolume));
                    return true;
                }
            }
            Thread.sleep(60);
        }
        return false;
    }

    static String token(String key, String secret) throws Exception {
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            var body = JSON.writeValueAsString(Map.of("grant_type","client_credentials","appkey",key,"appsecret",secret));
            var req = HttpRequest.newBuilder(URI.create("https://openapi.koreainvestment.com:9443/oauth2/tokenP"))
                    .timeout(Duration.ofSeconds(10)).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var res = client.send(req,HttpResponse.BodyHandlers.ofString());
            if (res.statusCode()!=200) throw new IllegalStateException("token");
            String token = JSON.readTree(res.body()).path("access_token").asString("");
            if (token.isBlank()) throw new IllegalStateException("token");
            return token;
        }
    }

    static String property(Properties keys, String name) {
        String value = keys.getProperty(name,"").strip().replaceAll("^[\\\"']|[\\\"']$","");
        if (value.isBlank()) throw new IllegalArgumentException("credentials");
        return value;
    }

    public static void main(String[] args) {
        String stage = "window";
        int result = 2;
        try {
            if (args.length!=1) throw new IllegalArgumentException();
            var venue = Venue.valueOf(args[0]);
            var start = switch (venue) {
                case NXT -> LocalDateTime.of(2026,12,28,16,0);
                case KRX -> LocalDateTime.of(2026,12,29,9,5);
                default -> throw new IllegalArgumentException();
            };
            var now = LocalDateTime.now(KST);
            if (now.isBefore(start) || !now.isBefore(start.plusMinutes(5))) throw new IllegalStateException();
            stage = "credentials";
            var props = new Properties();
            try (var in = Files.newBufferedReader(Path.of(".env"))) {
                props.load(in);
            }
            String key = property(props,"KIS_APP_KEY"), secret = property(props,"KIS_APP_SECRET");
            stage = "REST token";
            String token = token(key,secret);
            stage = "live";
            var trial = new DirectFeed(new MarketKey("005930",venue,start.toLocalDate()));
            try (var client = spy(new KisMarketClient())) {
                trial.observeClient(client);
                trial.attach(client,key,secret,token,Clock.system(KST));
                boolean passed = trial.verify(Duration.ofSeconds(150));
                synchronized (trial.feed) {
                    log("result",Map.of("passed",passed, "venue",venue.name(),"connections",trial.connections.get(),
                            "blocked",trial.blocked,"snapshots",trial.snapshots.get(),"invalid",trial.invalid,
                            "otherGaps",trial.unexpectedGaps,"latest",trial.current.summary()));
                }
                result = passed ? 0 : 1;
            }
        } catch (Exception failure) {
            log("failed",Map.of("stage",stage,"type",failure.getClass().getSimpleName()));
        }
        System.exit(result);
    }
}
