package com.stock.api.kis;

import com.stock.api.market.candle.CandleTimeline;
import com.stock.api.market.model.MarketKey;
import com.stock.api.kis.ratelimit.KisRestTransport;
import com.stock.api.market.recovery.MarketRecovery;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Explicitly opened, single-symbol, read-only domestic stock feed. */
@Component
public final class KisMarketClient implements AutoCloseable {
    private static final URI APPROVAL = URI.create("https://openapi.koreainvestment.com:9443/oauth2/Approval");
    private static final URI SOCKET = URI.create("ws://ops.koreainvestment.com:21000");
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json = new ObjectMapper();

    private final Set<KisMarketSession> sessions = ConcurrentHashMap.newKeySet();
    private final Set<KisMarketProvider> providers = ConcurrentHashMap.newKeySet();
    private boolean closed;
    private final KisRestTransport transport;

    public KisMarketClient() { this(KisRestTransport.shared()); }

    /** Reuse the configured key alias and priority queue across queries and order requests. */
    public KisMarketClient(KisRestTransport transport) {
        this.transport = Objects.requireNonNull(transport);
    }

    synchronized void track(KisMarketProvider provider) {
        if (closed) throw new IllegalStateException("Client closed");
        if (providers.stream().anyMatch(p -> p.accountId() == provider.accountId()))
            throw new IllegalStateException("Account already has an active provider");
        providers.add(provider);
    }

    void release(KisMarketProvider provider) { providers.remove(provider); }

    CompletableFuture<java.net.http.WebSocket> connect(java.net.http.WebSocket.Listener listener) {
        return http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5)).buildAsync(SOCKET, listener);
    }

    CompletableFuture<Long> snapshot(MarketKey market, String appKey, String secret,
                                     Supplier<CompletableFuture<String>> token) {
        return new KisSnapshots(http, json, KOREA, market.tradingDay(), market.symbol(), appKey, secret, token, transport)
                .price(market.venue());
    }

    CompletableFuture<Void> bookSnapshot(MarketKey market, String appKey, String secret,
                                         Supplier<CompletableFuture<String>> token) {
        return new KisSnapshots(http, json, KOREA, market.tradingDay(), market.symbol(), appKey, secret, token, transport)
                .book(market.venue());
    }

    CandleTimeline.HistoryRepair minuteRepair(Clock clock, String key, String secret,
                                              Supplier<String> token, Runnable beforeRequest) {
        return new KisMinuteRepair(http, clock, key, secret, token, beforeRequest, transport);
    }

    private static final Clock KOREA = Clock.system(ZoneId.of("Asia/Seoul"));

    /** Supply an account-scoped, non-blocking provider of valid REST access tokens. */
    public KisMarketSession openWithRest(String symbol, String appKey, String secret,
            MarketRecovery.Policy policy, Supplier<CompletableFuture<String>> accessToken,
            KisMarketSession.Events events) {
        LocalDate day = LocalDate.now(KOREA);
        var quotes = new KisSnapshots(http, json, KOREA, day, symbol, appKey, secret, accessToken, transport);
        return start(symbol, appKey, secret, policy, quotes::fetch, ignored -> events, day);
    }

    /** Explicit opt-in for an authenticated, owned account. No session opens at application startup. */
    public KisMarketSession openPublishing(Long accountId, String symbol, String appKey, String secret,
            MarketRecovery.Policy policy, Supplier<CompletableFuture<String>> accessToken,
            ApplicationEventPublisher publisher) {
        LocalDate day = LocalDate.now(KOREA);
        var market = new MarketKey(symbol, MarketKey.Venue.KRX, day);
        var quotes = new KisSnapshots(http, json, KOREA, day, symbol, appKey, secret, accessToken, transport);
        return start(symbol, appKey, secret, policy, quotes::fetch,
                recovery -> new KisMarketEvents(accountId, market, recovery, KOREA, publisher), day);
    }

    public KisMarketSession open(String symbol, String appKey, String secret,
            MarketRecovery.Policy policy, Supplier<CompletableFuture<Long>> snapshot,
            KisMarketSession.Events events) {
        return start(symbol, appKey, secret, policy, snapshot, ignored -> events, LocalDate.now(KOREA));
    }

    private synchronized KisMarketSession start(String symbol, String appKey, String secret,
            MarketRecovery.Policy policy, Supplier<CompletableFuture<Long>> snapshot,
            Function<MarketRecovery, KisMarketSession.Events> events, LocalDate day) {
        if (closed) throw new IllegalStateException("Client closed");
        if (appKey.isBlank() || secret.isBlank()) throw new IllegalArgumentException("Missing KIS credentials");
        Objects.requireNonNull(policy);
        var recovery = new MarketRecovery(policy, () -> System.nanoTime() / 1_000_000, day, KOREA);
        var session = new KisMarketSession(http, SOCKET, symbol, () -> approval(appKey, secret),
                recovery, snapshot, events.apply(recovery), sessions::remove);
        sessions.add(session);
        return session;
    }

    CompletableFuture<String> approval(String key, String secret) {
        var body = json.writeValueAsString(Map.of("grant_type", "client_credentials",
                "appkey", key, "secretkey", secret));
        var request = HttpRequest.newBuilder(APPROVAL).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            if (response.statusCode() != 200) throw new IllegalStateException("KIS approval failed");
            String value = json.readTree(response.body()).path("approval_key").asString("");
            if (value.isBlank()) throw new IllegalStateException("Missing KIS approval");
            return value;
        });
    }

    @Override public void close() {
        synchronized (this) { closed = true; }
        Set.copyOf(sessions).forEach(KisMarketSession::close);
        Set.copyOf(providers).forEach(KisMarketProvider::close);
        http.shutdownNow();
    }
}
