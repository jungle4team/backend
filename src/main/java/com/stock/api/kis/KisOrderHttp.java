package com.stock.api.kis;

import com.stock.api.market.model.NxtAfterMarket;
import com.stock.api.kis.ratelimit.KisRestExecutor.PermitUnavailable;
import com.stock.api.kis.ratelimit.KisRestExecutor.Priority;
import com.stock.api.kis.ratelimit.KisRestTransport;
import com.stock.api.order.kis.KisOrderTransport;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.NotDispatched;
import com.stock.api.order.guard.OrderBlock;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.CompletionException;
import com.stock.api.kis.ratelimit.KisRestExecutor.RateLimited;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Package-private. The account channel binds a short-lived grant only for the approved operation. */
final class KisOrderHttp implements KisOrderTransport {
    private static final Logger log = LoggerFactory.getLogger(KisOrderHttp.class);
    private static final String PATH = "/uapi/domestic-stock/v1/trading/";
    private static final Duration WAIT = Duration.ofSeconds(3);
    private final BrokerAccount account;
    private final Clock clock;
    private final URI origin;
    private final HttpClient http;
    private final ObjectMapper json;
    private final KisRestTransport rest;
    private final Supplier<Grant> grant;

    record Grant(KisCredentials credentials, KisGateway.Token token, KisRestTransport.OrderPermit permit) {
        // A correction must complete its own paginated availability check before reserving the POST.
        static Grant change(KisCredentials credentials, KisGateway.Token token) {
            return new Grant(credentials, token, null);
        }

        @Override public String toString() { return "Grant[redacted]"; }
    }

    KisOrderHttp(BrokerAccount account, Clock clock, HttpClient http, ObjectMapper json,
                 KisRestTransport rest, Supplier<Grant> grant, int testPort) {
        this.account = account;
        this.clock = clock.withZone(ZoneId.of("Asia/Seoul"));
        this.http = http;
        this.json = json;
        this.rest = rest;
        this.grant = grant;
        if (testPort < 0 || testPort > 65535) throw new IllegalArgumentException();
        origin = testPort == 0 ? URI.create("https://openapi.koreainvestment.com:9443")
                : URI.create("http://127.0.0.1:" + testPort);
    }

    private Grant requireGrant(BrokerAccount target) {
        Grant g = grant.get();
        if (!account.equals(target) || g == null || !KisCredentials.REAL.equals(g.credentials.environment()))
            throw unavailable();
        // Only local expiry checked before handoff proves that no order POST was attempted.
        if (!clock.instant().isBefore(g.token.expiresAt())) throw new NotDispatched();
        return g;
    }

    private static HttpRequest.Builder request(URI uri, Grant g, String trId) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("authorization", "Bearer " + g.token.value())
                .header("appkey", g.credentials.appKey()).header("appsecret", g.credentials.appSecret())
                .header("tr_id", trId).header("custtype", "P");
    }

    // Do not pass a throwable, request, response body or arbitrary broker text to the logger.
    static void diagnostic(String tr, long started, int status, String code, String stage, Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        if (error instanceof RateLimited limit) {
            stage = "RATE_LIMIT"; status = limit.status(); code = limit.code();
        } else if (error instanceof KisRestTransport.InvalidPayload invalid) {
            stage = "INVALID_PAYLOAD"; status = invalid.status();
        } else if (error instanceof HttpConnectTimeoutException) stage = "CONNECT_TIMEOUT";
        else if (error instanceof HttpTimeoutException) stage = "RESPONSE_TIMEOUT";
        else if (error instanceof javax.net.ssl.SSLException) stage = "TLS";
        else if (error instanceof java.net.ConnectException) stage = "CONNECT";
        else if (error instanceof java.io.IOException) stage = "IO";
        String safeCode = code != null && code.matches("[A-Z]{3,5}[0-9]{4,5}") ? code : "-";
        String operation = tr != null && Set.of("TTTC0011U", "TTTC0012U", "TTTC0013U", "TTTC0084R").contains(tr) ? tr : "-";
        log.warn("KIS order tr_id={} stage={} http={} msg_cd={} elapsedMs={}",
                operation, stage, status, safeCode, (System.nanoTime() - started) / 1_000_000);
    }

    @Override public Response send(Request order) {
        long started = System.nanoTime();
        String stage = "PREPARE";
        int status = 0;
        String code = null;
        try {
            Grant g = requireGrant(order.account());
            String endpoint = switch (order.trId()) {
                case "TTTC0012U", "TTTC0011U" -> "order-cash";
                case "TTTC0013U" -> "order-rvsecncl";
                default -> throw unavailable();
            };
            var venue = order.fields().get("EXCG_ID_DVSN_CD");
            boolean nxtLimit = "NXT".equals(venue) && endpoint.equals("order-cash")
                    && "00".equals(order.fields().get("ORD_DVSN")) && NxtAfterMarket.active(clock.instant());
            boolean cancel = endpoint.equals("order-rvsecncl") && "02".equals(order.fields().get("RVSE_CNCL_DVSN_CD"))
                    && ("NXT".equals(venue) || "SOR".equals(venue)) && "0".equals(order.fields().get("ORD_UNPR"));
            if (!(PATH + endpoint).equals(order.path()) || !("KRX".equals(venue) || nxtLimit || cancel)
                    || Boolean.getBoolean("jdk.httpclient.enableAllMethodRetry")) throw unavailable();
            var body = new HashMap<>(order.fields());
            body.put("CANO", g.credentials.accountNumber());
            body.put("ACNT_PRDT_CD", g.credentials.productCode());
            var req = request(origin.resolve(order.path()), g, order.trId())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            KisRestTransport.Response result;
            stage = "TRANSPORT";
            if ("TTTC0013U".equals(order.trId()) && g.permit == null) {
                LocalDate before = LocalDate.now(clock);
                try (var slot = rest.reserveOrder(WAIT, Duration.ofSeconds(1))) {
                    if (g != requireGrant(order.account()) || !before.equals(LocalDate.now(clock)))
                        throw unavailable();
                    result = slot.send(http, json, req);
                }
            } else {
                result = g.permit.send(http, json, req);
            }
            status = result.status();
            stage = "HTTP_STATUS";
            var root = result.body();
            code = root.path("msg_cd").asString("");
            if (status != 200) throw unavailable();
            stage = "INVALID_RESPONSE";
            code = text(root, "msg_cd");
            var output = root.path("output");
            if (root.has("OUTPUT") || (!output.isMissingNode() && !output.isNull() && !output.isObject())) throw unavailable();
            var response = new Response(text(root, "rt_cd"), code,
                    text(output, "krx_fwdg_ord_orgno"), text(output, "odno"));
            if (!"0".equals(response.resultCode())) {
                diagnostic(order.trId(), started, status, code,
                        "1".equals(response.resultCode()) ? "BROKER_ERROR" : "INVALID_RESULT", null);
            } else {
                stage = "INVALID_RECEIPT";
                new Reference(account, LocalDate.now(clock), response.branch(), response.orderNumber());
            }
            return response;
        } catch (NotDispatched blocked) {
            throw blocked;
        } catch (PermitUnavailable refused) {
            throw new NotDispatched();
        } catch (RuntimeException failure) {
            diagnostic(order.trId(), started, status, code, stage, failure);
            // Never carry credential-bearing URIs, broker payloads or token errors over this boundary.
            throw unavailable();
        }
    }

    private record Cursor(String fk, String nk) {}

    @Override public Available available(Reference original) {
        return available(original, null);
    }

    @Override public Available available(Reference original, CancelTarget target) {
        long started = System.nanoTime();
        String stage = "PREPARE";
        int status = 0;
        String code = null;
        try {
            Cursor cursor = new Cursor("", "");
            var seen = new HashSet<Cursor>();
            Available found = null;
            for (int page = 0; page < 10; page++) {
                stage = "PREPARE";
                status = 0;
                code = null;
                Grant g = requireGrant(original.account());
                if (g.permit != null || !original.tradingDay().equals(LocalDate.now(clock))) throw unavailable();
                var uri = UriComponentsBuilder.fromUri(origin).path(PATH + "inquire-psbl-rvsecncl")
                        .queryParam("CANO", g.credentials.accountNumber())
                        .queryParam("ACNT_PRDT_CD", g.credentials.productCode())
                        .queryParam("INQR_DVSN_1", "0").queryParam("INQR_DVSN_2", "0")
                        .queryParam("CTX_AREA_FK100", "{fk}").queryParam("CTX_AREA_NK100", "{nk}")
                        .encode().buildAndExpand(cursor.fk(), cursor.nk()).toUri();
                var req = request(uri, g, "TTTC0084R").header("tr_cont", page == 0 ? "" : "N").GET().build();
                stage = "READ";
                var result = rest.send(http, json, req, Priority.ORDER, WAIT).result().toCompletableFuture().join();
                stage = "RESPONSE";
                status = result.status();
                JsonNode root = result.body();
                code = root.path("msg_cd").asString("");
                if (result.status() != 200 || !"0".equals(text(root, "rt_cd")) || !root.path("output").isArray())
                    throw unavailable();
                stage = "MATCH";
                for (var row : root.path("output")) {
                    if (!original.orderNumber().equals(text(row, "odno"))
                            || !original.branch().equals(text(row, "ord_gno_brno"))) continue;
                    String quantity = text(row, "psbl_qty");
                    String venue = target == null ? "KRX" : target.venue();
                    if (found != null || !venue.equals(text(row, "excg_id_dvsn_cd"))
                            || target != null && !matches(row, target)
                            || quantity == null || !quantity.matches("[0-9]+")) throw unavailable();
                    found = new Available(original, Long.parseLong(quantity));
                }
                if (Set.of("", "D", "E").contains(result.continuation())) {
                    stage = "NO_MATCH_OR_DAY_CHANGED";
                    if (found == null || !original.tradingDay().equals(LocalDate.now(clock))) throw unavailable();
                    return found;
                }
                stage = "PAGING";
                if (!Set.of("M", "F").contains(result.continuation())) throw unavailable();
                JsonNode fk = root.path("ctx_area_fk100"), nk = root.path("ctx_area_nk100");
                if (!fk.isString() || !nk.isString() || nk.asString().isBlank()) throw unavailable();
                cursor = new Cursor(fk.asString(), nk.asString());
                if (!seen.add(cursor)) throw unavailable();
            }
            throw unavailable();
        } catch (RuntimeException failure) {
            diagnostic("TTTC0084R", started, status, code, stage, failure);
            throw new OrderBlock(OrderBlock.Reason.CHANGE_CAPACITY_UNAVAILABLE);
        }
    }

    private static boolean matches(JsonNode row, CancelTarget target) {
        String side = target.side() == com.stock.api.order.port.OrderGateway.Side.SELL ? "01" : "02";
        String original = text(row, "orgn_odno");
        return (original == null || original.matches("0+"))
                && target.symbol().equals(text(row, "pdno")) && side.equals(text(row, "sll_buy_dvsn_cd"))
                && (target.price() == 0 ? "01" : "00").equals(text(row, "ord_dvsn_cd"))
                && Long.parseLong(text(row, "ord_qty")) == target.quantity()
                && Long.parseLong(text(row, "tot_ccld_qty")) == target.filled()
                && new java.math.BigDecimal(text(row, "ord_unpr")).longValueExact() == target.price();
    }

    private static String text(JsonNode node, String field) {
        JsonNode lower = node.path(field), upper = node.path(field.toUpperCase(Locale.ROOT));
        if (!lower.isMissingNode() && !upper.isMissingNode() && !lower.equals(upper)) throw unavailable();
        JsonNode value = lower.isMissingNode() ? upper : lower;
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isString()) throw unavailable();
        return value.asString().isBlank() ? null : value.asString().strip();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Invalid or unavailable KIS order response");
    }
}
