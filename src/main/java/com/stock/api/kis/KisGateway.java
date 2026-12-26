package com.stock.api.kis;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Map;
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
@Profile("local & !prod")
class KisGateway {
    record Token(String value, Instant expiresAt) {
        @Override public String toString() { return "Token[redacted]"; }
    }
    record Page(JsonNode body, String continuation) {
        @Override public String toString() { return "Page[redacted]"; }
    }
    static final class TokenExpired extends RuntimeException {}

    private static final DateTimeFormatter EXPIRY = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final URI origin;

    @Autowired
    KisGateway(ObjectMapper json) {
        this.json = json;
        this.origin = URI.create("https://openapi.koreainvestment.com:9443");
    }

    // 테스트 대역에는 루프백 포트만 주입할 수 있다.
    KisGateway(ObjectMapper json, int loopbackPort) {
        if (loopbackPort < 1 || loopbackPort > 65535) throw new IllegalArgumentException();
        this.json = json;
        this.origin = URI.create("http://127.0.0.1:" + loopbackPort);
    }

    Token issue(KisCredentials input) {
        if (!KisCredentials.REAL.equals(input.environment())) throw new IllegalArgumentException();
        byte[] payload = json.writeValueAsBytes(Map.of("grant_type", "client_credentials",
                "appkey", input.appKey(), "appsecret", input.appSecret()));
        var request = request(origin.resolve("/oauth2/tokenP"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
        JsonNode body = send(request, true).body();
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

    Page currentPrice(KisCredentials input, Token token, KisReadRequest.Market market, String symbol) {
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

    private Page read(URI uri, String transaction, KisCredentials input, Token token, boolean next) {
        if (!KisCredentials.REAL.equals(input.environment())) throw new IllegalArgumentException();
        var request = request(uri).header("authorization", "Bearer " + token.value())
                .header("appkey", input.appKey()).header("appsecret", input.appSecret())
                .header("tr_id", transaction).header("custtype", "P")
                .header("tr_cont", next ? "N" : "").GET().build();
        return send(request, false);
    }

    private HttpRequest.Builder request(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(6))
                .header("Content-Type", "application/json; charset=utf-8");
    }

    private Page send(HttpRequest request, boolean issuance) {
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            int status = response.statusCode();
            if (status == 429 || status == 503) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            if (status == 504) throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
            JsonNode body;
            try {
                body = json.readTree(response.body());
            } catch (tools.jackson.core.JacksonException e) {
                if (status == 401 || status == 403) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                throw invalid();
            }
            if ((status == 401 || status == 403) && (body == null || !body.isObject())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            if (body == null || !body.isObject()) throw invalid();
            String code = body.path("msg_cd").asString(body.path("error_code").asString(""));
            if ("EGW00201".equals(code) || "EGW00133".equals(code)) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
            if (!issuance && "EGW00123".equals(code)) throw new TokenExpired();
            if (status == 401 || status == 403 || status == 400 && issuance
                    || "EGW00121".equals(code) || "EGW00122".equals(code)
                    || "EGW00102".equals(code) || "EGW00103".equals(code)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            if (status != 200 || !issuance && !"0".equals(required(body, "rt_cd"))) throw invalid();
            return new Page(body, response.headers().firstValue("tr_cont").orElse("").trim());
        } catch (HttpTimeoutException e) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (IOException e) {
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
