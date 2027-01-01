package com.stock.api.kis;

import com.stock.api.market.candle.CandleTimeline;
import com.stock.api.kis.ratelimit.KisRestExecutor.Priority;
import com.stock.api.kis.ratelimit.KisRestTransport;
import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.MarketKey;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static com.stock.api.market.stream.MarketDataProvider.KST;

/** Same-day, read-only minute recovery. Invoke on the candle worker, never on a socket thread. */
public final class KisMinuteRepair implements CandleTimeline.HistoryRepair {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BASE = "https://openapi.koreainvestment.com:9443/uapi/domestic-stock/v1/"
            + "quotations/inquire-time-itemchartprice";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss").withResolverStyle(ResolverStyle.STRICT);
    private final Clock clock;
    private final Pages pages;

    @FunctionalInterface
    interface Pages { JsonNode fetch(MarketKey market, LocalTime cursor) throws IOException, InterruptedException; }

    KisMinuteRepair(Clock clock, Pages pages) {
        this.clock = clock;
        this.pages = pages;
    }

    /** beforeRequest shares the authenticated account's REST request budget. */
    public KisMinuteRepair(HttpClient http, Clock clock, String key, String secret, Supplier<String> token,
                           Runnable beforeRequest) {
        this(http, clock, key, secret, token, beforeRequest, KisRestTransport.shared());
    }

    public KisMinuteRepair(HttpClient http, Clock clock, String key, String secret, Supplier<String> token,
                           Runnable beforeRequest, KisRestTransport transport) {
        Objects.requireNonNull(transport);
        if (http.followRedirects() != HttpClient.Redirect.NEVER) throw new IllegalArgumentException("Redirects disabled");
        this.clock = clock;
        pages = (market, cursor) -> {
            var code = switch (market.venue()) {
                case KRX -> "J";
                case NXT -> "NX";
                case INTEGRATED -> "UN";
            };
            var uri = URI.create(BASE + "?FID_COND_MRKT_DIV_CODE=" + code + "&FID_INPUT_ISCD=" + market.symbol()
                    + "&FID_INPUT_HOUR_1=" + TIME.format(cursor) + "&FID_PW_DATA_INCU_YN=N&FID_ETC_CLS_CODE=");
            beforeRequest.run();
            var access = token.get();
            if (access == null || access.isBlank()) throw new IOException("Missing authorization");
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                    .headers("authorization", "Bearer " + access, "appkey", key, "appsecret", secret,
                            "tr_id", "FHKST03010200", "custtype", "P").GET().build();
            var ticket = transport.send(http, JSON, request, Priority.QUERY, Duration.ofSeconds(8));
            try {
                var response = ticket.result().toCompletableFuture().get();
                if (response.status() != 200) throw new IOException("Minute request failed");
                return response.body();
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException unavailable) {
                throw new IOException("Minute query unavailable");
            } catch (InterruptedException stop) {
                ticket.cancel();
                throw stop;
            }
        };
    }

    @Override public Optional<CandleTimeline.Repair> load(MarketKey market, LocalTime from, LocalTime through) {
        var now = clock.instant().atZone(KST);
        if (!now.toLocalDate().equals(market.tradingDay()) || from.isAfter(through)
                || !now.toLocalTime().withSecond(0).withNano(0).isAfter(through)) return Optional.empty();
        try {
            return read(market, from, through, now.toLocalTime());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | IllegalArgumentException | DateTimeException | ArithmeticException
                 | java.util.concurrent.RejectedExecutionException | tools.jackson.core.JacksonException invalid) {
            return Optional.empty();
        }
    }

    private Optional<CandleTimeline.Repair> read(MarketKey market, LocalTime from, LocalTime through,
                                                  LocalTime cursor) throws IOException, InterruptedException {
        var rows = new TreeMap<LocalTime, MinuteCandle>();
        var day = market.tradingDay().format(DateTimeFormatter.BASIC_ISO_DATE);
        long cumulative = -1;
        boolean laterBar = false;
        for (int page = 0; page < 50; page++) {
            var body = pages.fetch(market, cursor);
            if (!"0".equals(body.path("rt_cd").asString("")) || !body.path("output2").isArray())
                return Optional.empty();
            // Only the first response's head and its own post-boundary bars form one snapshot.
            if (page == 0) cumulative = number(body.path("output1"), "acml_vol");
            LocalTime earliest = null;
            var seen = new HashSet<LocalTime>();
            for (var r : body.path("output2")) {
                if (!r.path("stck_bsop_date").asString("").equals(day)) continue;
                var time = LocalTime.parse(r.path("stck_cntg_hour").asString(""), TIME);
                if (time.getSecond() != 0 || time.isAfter(cursor) || !seen.add(time)) return Optional.empty();
                if (earliest == null || time.isBefore(earliest)) earliest = time;
                if (time.isBefore(from)) continue;
                long volume = number(r, "cntg_vol");
                if (time.isAfter(through)) {
                    if (page != 0) return Optional.empty();
                    laterBar = true;
                    cumulative = Math.subtractExact(cumulative, volume);
                } else {
                    rows.put(time, confirmed(market, time, r, volume));
                }
            }
            if (!laterBar || earliest == null || cumulative < 0) return Optional.empty();
            if (!earliest.isAfter(from))
                return Optional.of(new CandleTimeline.Repair(List.copyOf(rows.values()), cumulative));
            cursor = earliest.minusMinutes(1);
        }
        return Optional.empty();
    }

    /** Read only completed bars at or before the requested cursor. This never establishes a tick checkpoint. */
    List<MinuteCandle> historyPage(MarketKey market, LocalTime cursor) throws IOException, InterruptedException {
        var body = pages.fetch(market, cursor);
        if (!"0".equals(body.path("rt_cd").asString("")) || !body.path("output2").isArray())
            throw new IOException("Invalid minute history page");
        var symbol = body.path("output1").path("stck_shrn_iscd");
        if (!symbol.isMissingNode() && !market.symbol().equals(symbol.asString("")))
            throw new IOException("Unexpected symbol");
        var rows = new TreeMap<LocalTime, MinuteCandle>();
        for (var row : body.path("output2")) {
            var day = LocalDate.parse(row.path("stck_bsop_date").asString(""), DateTimeFormatter.BASIC_ISO_DATE);
            if (day.isBefore(market.tradingDay())) continue;
            var time = LocalTime.parse(row.path("stck_cntg_hour").asString(""), TIME);
            if (!day.equals(market.tradingDay()) || time.isAfter(cursor) || time.getSecond() != 0
                    || rows.containsKey(time)) throw new IOException("Invalid history boundary");
            rows.put(time, confirmed(market, time, row, number(row, "cntg_vol")));
        }
        return List.copyOf(rows.values());
    }

    private static MinuteCandle confirmed(MarketKey market, LocalTime time, JsonNode r, long volume) {
        return new MinuteCandle(market, time, number(r, "stck_oprc"), number(r, "stck_hgpr"),
                number(r, "stck_lwpr"), number(r, "stck_prpr"), volume, MinuteCandle.State.CONFIRMED);
    }

    private static long number(JsonNode row, String name) {
        var s = row.path(name).asString("").strip();
        if (!s.matches("[0-9]{1,19}")) throw new IllegalArgumentException("Invalid minute field");
        return Long.parseLong(s);
    }
}
