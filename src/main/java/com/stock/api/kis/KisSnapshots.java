package com.stock.api.kis;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.kis.ratelimit.KisRestExecutor.Priority;
import com.stock.api.kis.ratelimit.KisRestTransport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** REST is a continuity checkpoint only. Never publish a REST quote as a live tick. */
final class KisSnapshots {
    private static final String BASE =
            "https://openapi.koreainvestment.com:9443/uapi/domestic-stock/v1/quotations/";
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("HHmmss").withResolverStyle(ResolverStyle.STRICT);
    private final KisRestTransport transport;
    private final HttpClient http;
    private final ObjectMapper json;
    private final Clock clock;
    private final LocalDate day;
    private final String symbol, key, secret;
    private final Supplier<CompletableFuture<String>> accessToken;

    KisSnapshots(HttpClient http, ObjectMapper json, Clock clock, LocalDate day, String symbol,
                 String key, String secret, Supplier<CompletableFuture<String>> accessToken) {
        this(http, json, clock, day, symbol, key, secret, accessToken, KisRestTransport.shared());
    }

    KisSnapshots(HttpClient http, ObjectMapper json, Clock clock, LocalDate day, String symbol,
                 String key, String secret, Supplier<CompletableFuture<String>> accessToken,
                 KisRestTransport transport) {
        this.transport = Objects.requireNonNull(transport);
        this.http = http;
        this.json = json;
        this.clock = clock;
        this.day = day;
        this.symbol = symbol;
        this.key = key;
        this.secret = secret;
        this.accessToken = Objects.requireNonNull(accessToken);
    }

    CompletableFuture<Long> fetch() {
        return accessToken.get().thenCompose(token -> {
            var price = price(token, Venue.KRX);
            return price.thenCombine(book(token, Venue.KRX), (volume, ignored) -> volume);
        });
    }

    CompletableFuture<Long> price(Venue venue) {
        return accessToken.get().thenCompose(token -> price(token, venue));
    }

    CompletableFuture<Void> book(Venue venue) {
        return accessToken.get().thenCompose(token -> book(token, venue));
    }

    private CompletableFuture<Long> price(String token, Venue venue) {
        return get(token, venue, "inquire-price", "FHKST01010100").thenApply(this::volume);
    }

    private CompletableFuture<Void> book(String token, Venue venue) {
        return get(token, venue, "inquire-asking-price-exp-ccn", "FHKST01010200").thenAccept(this::validate);
    }

    private CompletableFuture<JsonNode> get(String token, Venue venue, String path, String id) {
        if (token == null || token.isBlank() || !day.equals(LocalDate.now(clock)))
            throw new IllegalStateException("Invalid KIS session");
        String market = switch (venue) {
            case KRX -> "J";
            case NXT -> "NX";
            case INTEGRATED -> "UN";
        };
        var uri = URI.create(BASE + path + "?FID_COND_MRKT_DIV_CODE=" + market + "&FID_INPUT_ISCD=" + symbol);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(4))
                .headers("authorization", "Bearer " + token, "appkey", key, "appsecret", secret,
                        "tr_id", id, "custtype", "P", "content-type", "application/json")
                .GET().build();
        return transport.send(http, json, request, Priority.QUERY, Duration.ofSeconds(8))
                .result().toCompletableFuture().thenApply(response -> {
            if (response.status() != 200) throw new IllegalStateException("Quote request failed");
            var data = response.body();
            if (!"0".equals(data.path("rt_cd").asString(""))) {
                throw new IllegalStateException("Quote rejected");
            }
            return data;
        });
    }

    private void checkIdentity(JsonNode row) {
        if (!symbol.equals(row.path("stck_shrn_iscd").asString(""))
                || (row.has("stck_bsop_date") && !day.format(DateTimeFormatter.BASIC_ISO_DATE)
                        .equals(row.path("stck_bsop_date").asString("")))) {
            throw new IllegalArgumentException("Wrong quote identity");
        }
    }

    private static long number(JsonNode row, String field) {
        String value = row.path(field).asString("");
        if (!value.matches("[0-9]+")) throw new IllegalArgumentException("Invalid " + field);
        return Long.parseLong(value);
    }

    private long volume(JsonNode price) {
        var trade = price.path("output");
        checkIdentity(trade);
        if (!day.equals(LocalDate.now(clock)) || number(trade, "stck_prpr") == 0
                || !"N".equals(trade.path("temp_stop_yn").asString("")))
            throw new IllegalArgumentException("Unusable trade checkpoint");
        return number(trade, "acml_vol");
    }

    private void validate(JsonNode book) {
        var levels = book.path("output1");
        checkIdentity(book.path("output2"));
        LocalTime.parse(levels.path("aspr_acpt_hour").asString(""), TIME);
        long ask = number(levels, "askp1"), bid = number(levels, "bidp1");
        if (!day.equals(LocalDate.now(clock)) || (ask > 0 && bid > ask))
            throw new IllegalArgumentException("Unusable quote");
    }
}
