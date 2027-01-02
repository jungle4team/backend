package com.stock.api.kis;

import com.stock.api.common.exception.AccessDenied;
import com.stock.api.kis.ratelimit.KisRestExecutor;
import com.stock.api.kis.ratelimit.KisRestTransport;
import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 외부 응답 원문과 요청 URL이 예외 메시지에 남지 않게 전송 경계에서 변환한다. */
@Component
@Profile(KisProfiles.ACCOUNT)
class KisGateway {
    record Token(String value, Instant expiresAt) {
        @Override public String toString() { return "Token[redacted]"; }
    }
    record Page(JsonNode body, String continuation) {
        @Override public String toString() { return "Page[redacted]"; }
    }
    static final class TokenRejected extends RuntimeException {}

    private static final Logger log = LoggerFactory.getLogger(KisGateway.class);

    private static final DateTimeFormatter EXPIRY = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final URI origin;
    private final KisRestTransport rest;

    @Autowired
    KisGateway(ObjectMapper json) {
        this.json = json;
        this.rest = KisRestTransport.shared();
        this.origin = URI.create("https://openapi.koreainvestment.com:9443");
    }

    // 테스트 대역에는 루프백 포트만 주입할 수 있다.
    KisGateway(ObjectMapper json, int loopbackPort) {
        this(json, loopbackPort, KisRestTransport.shared());
    }

    KisGateway(ObjectMapper json, int loopbackPort, KisRestTransport rest) {
        this.rest = rest;
        if (loopbackPort < 1 || loopbackPort > 65535) throw new IllegalArgumentException();
        this.json = json;
        this.origin = URI.create("http://127.0.0.1:" + loopbackPort);
    }

    Token issue(KisCredentials input) {
        if (!KisCredentials.REAL.equals(input.environment())) throw new IllegalArgumentException();
        return issueKey(new Keys(input.appKey(), input.appSecret()));
    }

    record Keys(String appKey, String appSecret) {
        @Override public String toString() { return "Keys[redacted]"; }
    }

    Token issueKey(Keys input) {
        byte[] payload = json.writeValueAsBytes(Map.of("grant_type", "client_credentials",
                "appkey", input.appKey(), "appsecret", input.appSecret()));
        var request = request(origin.resolve("/oauth2/tokenP"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
        JsonNode body = send(request, true, KisRestExecutor.Priority.QUERY).body();
        try {
            String token = required(body, "access_token");
            Instant expiry = LocalDateTime.parse(required(body, "access_token_token_expired"), EXPIRY)
                    .atZone(ZoneId.of("Asia/Seoul")).toInstant();
            if (!token.matches("[!-~]+")) throw invalid();
            return new Token(token, expiry);
        } catch (DateTimeException e) {
            throw invalid();
        }
    }

    Page balance(KisCredentials input, Token token, String fk, String nk, boolean next) {
        URI uri = UriComponentsBuilder.fromUri(origin)
                .path("/uapi/domestic-stock/v1/trading/inquire-balance")
                .queryParam("CANO", input.accountNumber()).queryParam("ACNT_PRDT_CD", input.productCode())
                .queryParam("AFHR_FLPR_YN", "N").queryParam("OFL_YN", "")
                .queryParam("INQR_DVSN", "02").queryParam("UNPR_DVSN", "01")
                .queryParam("FUND_STTL_ICLD_YN", "N").queryParam("FNCG_AMT_AUTO_RDPT_YN", "N")
                .queryParam("PRCS_DVSN", "00").queryParam("CTX_AREA_FK100", "{fk}")
                .queryParam("CTX_AREA_NK100", "{nk}").encode().buildAndExpand(fk, nk).toUri();
        return read(uri, "TTTC8434R", input, token, next);
    }

    Page dailyOrders(KisCredentials input, Token token, LocalDate date, String fk, String nk, boolean next) {
        return orders(input, token, date, date, "", false, fk, nk, next, KisRestExecutor.Priority.ORDER);
    }

    Page periodOrders(KisCredentials input, Token token, LocalDate from, LocalDate to, String symbol,
                      boolean archived, String fk, String nk, boolean next) {
        return orders(input, token, from, to, symbol, archived, fk, nk, next, KisRestExecutor.Priority.QUERY);
    }

    private Page orders(KisCredentials input, Token token, LocalDate from, LocalDate to, String symbol,
                        boolean archived, String fk, String nk, boolean next, KisRestExecutor.Priority priority) {
        URI uri = UriComponentsBuilder.fromUri(origin)
                .path("/uapi/domestic-stock/v1/trading/inquire-daily-ccld")
                .queryParam("CANO", input.accountNumber()).queryParam("ACNT_PRDT_CD", input.productCode())
                .queryParam("INQR_STRT_DT", from.format(DateTimeFormatter.BASIC_ISO_DATE))
                .queryParam("INQR_END_DT", to.format(DateTimeFormatter.BASIC_ISO_DATE))
                .queryParam("SLL_BUY_DVSN_CD", "00").queryParam("CCLD_DVSN", "00")
                .queryParam("INQR_DVSN", "00").queryParam("INQR_DVSN_3", "00")
                .queryParam("INQR_DVSN_1", "").queryParam("PDNO", symbol)
                .queryParam("ORD_GNO_BRNO", "").queryParam("ODNO", "").queryParam("EXCG_ID_DVSN_CD", "ALL")
                .queryParam("CTX_AREA_FK100", "{fk}").queryParam("CTX_AREA_NK100", "{nk}")
                .encode().buildAndExpand(fk, nk).toUri();
        return read(uri, archived ? "CTSC9215R" : "TTTC0081R", input, token, next, priority);
    }

    Page tradeProfit(KisCredentials input, Token token, LocalDate date, String symbol,
                     String fk, String nk, boolean next) {
        return tradeProfit(input, token, date, date, symbol, fk, nk, next);
    }

    Page tradeProfit(KisCredentials input, Token token, LocalDate from, LocalDate to, String symbol,
                     String fk, String nk, boolean next) {
        URI uri = UriComponentsBuilder.fromUri(origin)
                .path("/uapi/domestic-stock/v1/trading/inquire-period-trade-profit")
                .queryParam("CANO", input.accountNumber()).queryParam("ACNT_PRDT_CD", input.productCode())
                .queryParam("SORT_DVSN", "02").queryParam("CBLC_DVSN", "00")
                .queryParam("INQR_STRT_DT", from.format(DateTimeFormatter.BASIC_ISO_DATE))
                .queryParam("INQR_END_DT", to.format(DateTimeFormatter.BASIC_ISO_DATE))
                .queryParam("PDNO", symbol).queryParam("CTX_AREA_FK100", "{fk}")
                .queryParam("CTX_AREA_NK100", "{nk}").encode().buildAndExpand(fk, nk).toUri();
        return read(uri, "TTTC8715R", input, token, next);
    }

    Page buyableAmount(KisCredentials input, Token token, String symbol, Long limitPriceKrw) {
        URI uri = UriComponentsBuilder.fromUri(origin)
                .path("/uapi/domestic-stock/v1/trading/inquire-psbl-order")
                .queryParam("CANO", input.accountNumber()).queryParam("ACNT_PRDT_CD", input.productCode())
                .queryParam("PDNO", symbol)
                .queryParam("ORD_UNPR", limitPriceKrw == null ? "0" : limitPriceKrw.toString())
                .queryParam("ORD_DVSN", limitPriceKrw == null ? "01" : "00")
                .queryParam("CMA_EVLU_AMT_ICLD_YN", "N").queryParam("OVRS_ICLD_YN", "N")
                .build().toUri();
        return read(uri, "TTTC8908R", input, token, false);
    }

    Page sellableQuantity(KisCredentials input, Token token, String symbol) {
        URI uri = UriComponentsBuilder.fromUri(origin)
                .path("/uapi/domestic-stock/v1/trading/inquire-psbl-sell")
                .queryParam("CANO", input.accountNumber()).queryParam("ACNT_PRDT_CD", input.productCode())
                .queryParam("PDNO", symbol).build().toUri();
        return read(uri, "TTTC8408R", input, token, false);
    }

    Page currentPrice(Keys input, Token token, KisReadRequest.Market market, String symbol) {
        String code = switch (market) {
            case KRX -> "J";
            case NXT -> "NX";
            case INTEGRATED -> "UN";
        };
        URI uri = UriComponentsBuilder.fromUri(origin)
                .path("/uapi/domestic-stock/v1/quotations/inquire-price")
                .queryParam("FID_COND_MRKT_DIV_CODE", code)
                .queryParam("FID_INPUT_ISCD", symbol).build().toUri();
        return read(uri, "FHKST01010100", input, token, false);
    }

    // A fixed broker settlement check. The account cannot select a public quote endpoint or query.
    LocalDate settlementDay(KisCredentials input, Token token, LocalDate day) {
        var request = KisSettlementCalendar.request(day);
        var result = read(quoteUri(request), request.endpoint().trId(), input, token, false);
        return KisSettlementCalendar.secondDay(day, result.body());
    }

    Page quote(Keys input, Token token, KisReadRequest.QuotePage page) {
        return read(quoteUri(page), page.endpoint().trId(), input, token, false);
    }

    private URI quoteUri(KisReadRequest.QuotePage page) {
        var builder = UriComponentsBuilder.fromUri(origin).path(page.endpoint().path());
        page.query().forEach((name, value) -> builder.queryParam(name, value));
        return builder.build().encode().toUri();
    }

    private Page read(URI uri, String transaction, KisCredentials input, Token token, boolean next) {
        var priority = switch (transaction) {
            case "TTTC8908R", "TTTC8408R" -> KisRestExecutor.Priority.ORDER;
            default -> KisRestExecutor.Priority.QUERY;
        };
        return read(uri, transaction, input, token, next, priority);
    }

    private Page read(URI uri, String transaction, KisCredentials input, Token token, boolean next,
                      KisRestExecutor.Priority priority) {
        if (!KisCredentials.REAL.equals(input.environment())) throw new IllegalArgumentException();
        return read(uri, transaction, new Keys(input.appKey(), input.appSecret()), token, next, priority);
    }

    private Page read(URI uri, String transaction, Keys input, Token token, boolean next) {
        return read(uri, transaction, input, token, next, KisRestExecutor.Priority.QUERY);
    }

    private Page read(URI uri, String transaction, Keys input, Token token, boolean next,
                      KisRestExecutor.Priority priority) {
        var request = request(uri).header("authorization", "Bearer " + token.value())
                .header("appkey", input.appKey()).header("appsecret", input.appSecret())
                .header("tr_id", transaction).header("custtype", "P")
                .header("tr_cont", next ? "N" : "").GET().build();
        return send(request, false, priority);
    }

    private HttpRequest.Builder request(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(9))
                .header("Content-Type", "application/json; charset=utf-8");
    }

    private Page send(HttpRequest request, boolean issuance, KisRestExecutor.Priority priority) {
        try {
            if (issuance) return decode(client.send(request, HttpResponse.BodyHandlers.ofByteArray()), true);
            return rest.read(client, request, priority, response -> decode(response, false))
                    .result().toCompletableFuture().get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TokenRejected rejected) throw rejected;
            if (cause instanceof ResponseStatusException response) throw response;
            if (cause instanceof AccessDenied denied) throw denied;
            if (cause instanceof HttpTimeoutException) throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
            if (cause instanceof KisRestExecutor.RateLimited || cause instanceof KisRestExecutor.QueueTimeout)
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            throw invalid();
        } catch (RejectedExecutionException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (HttpTimeoutException e) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (IOException e) {
            throw invalid();
        }
    }

    private Page decode(HttpResponse<byte[]> response, boolean issuance) {
        int status = response.statusCode();
        JsonNode body;
        try {
            body = json.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.body());
        } catch (tools.jackson.core.JacksonException e) {
            body = null;
        }
        boolean parsed = body != null && body.isObject();
        String code = parsed ? body.path("msg_cd").asString(body.path("error_code").asString("")) : "";
        boolean rejected = "EGW00121".equals(code) || "EGW00123".equals(code);
        boolean limited = KisRestExecutor.RateLimited.throughputExceeded(code) || "EGW00133".equals(code);
        boolean denied = "EGW00122".equals(code) || "EGW00102".equals(code) || "EGW00103".equals(code);
        boolean success = parsed && (issuance ? body.hasNonNull("access_token")
                : "0".equals(body.path("rt_cd").asString("")));
        if (status != 200 || !success || rejected || limited || denied) {
            // 거래 ID는 서버가 정한 상수만 사용한다. 원문과 외부 메시지는 로그에 남기지 않는다.
            log.warn("KIS tr_id={} msg_cd={}", response.request().headers().firstValue("tr_id").orElse("TOKEN"),
                    code.matches("[A-Z]{2,5}[0-9]{3,5}") ? code : "UNKNOWN");
        }
        if (!issuance && (status == 429 || limited)) throw new KisRestExecutor.RateLimited();
        if (status == 429 || status == 503 || limited) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (status == 504) throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
        if (!issuance && rejected) throw new TokenRejected();
        if (status == 401 || status == 403 || status == 400 && issuance || denied || rejected) {
            throw new AccessDenied(AccessDenied.Reason.KIS_AUTH_FAILED);
        }
        if (status != 200 || !success) throw invalid();
        return new Page(body, response.headers().firstValue("tr_cont").orElse("").trim());
    }

    static BigDecimal decimal(JsonNode row, String field) {
        try {
            return new BigDecimal(required(row, field));
        } catch (NumberFormatException e) {
            throw invalid();
        }
    }

    static String required(JsonNode node, String name) {
        var value = node.path(name);
        if (!value.isString() && !value.isNumber()) throw invalid();
        String text = value.asString().strip();
        if (text.isEmpty()) throw invalid();
        return text;
    }

    static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY);
    }
}
