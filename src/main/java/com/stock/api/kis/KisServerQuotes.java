package com.stock.api.kis;

import com.stock.api.market.quote.KisQuoteSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** The server's quote-only grant. No personal account, HTS ID, balance or order operation. */
@Component
@Profile("local & !prod & !demo")
public final class KisServerQuotes implements KisQuoteSource.Reads {
    record Keys(String appKey, String appSecret) {
        @Override public String toString() { return "MarketKeys[redacted]"; }
    }

    private final KisGateway gateway;
    private final Keys keys;
    private final String serverKey;
    private final String collectorFingerprint;
    private KisGateway.Token cached;
    private Instant retryAt = Instant.MIN;

    KisServerQuotes(KisGateway gateway, boolean enabled, String key, String secret) {
        this(gateway, enabled, key, secret, "");
    }

    @Autowired
    KisServerQuotes(KisGateway gateway, @Value("${market.server.sharing-enabled:false}") boolean enabled,
                    @Value("${market.server.app-key:}") String key, @Value("${market.server.app-secret:}") String secret,
                    @Value("${market.collector.key-sha256:}") String fingerprint) {
        this.gateway = gateway;
        serverKey = key;
        collectorFingerprint = fingerprint;
        if (!fingerprint.isEmpty() && (!fingerprint.matches("[0-9a-f]{64}") || reservedForCollector(key)))
            throw new IllegalArgumentException("Invalid or overlapping collector key configuration");
        keys = enabled && key.matches("[!-~]{1,256}") && secret.matches("[!-~]{1,512}")
                ? new Keys(key, secret) : null;
    }

    boolean enabled() { return keys != null; }

    Keys keys() {
        if (keys == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return keys;
    }

    // The collector never shares credentials or a socket with this process.
    boolean reserved(String key) {
        return serverKey.equals(key) || reservedForCollector(key);
    }

    private boolean reservedForCollector(String key) {
        if (collectorFingerprint.isEmpty()) return false;
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return collectorFingerprint.equals(HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    synchronized KisGateway.Token token() {
        var now = Instant.now();
        if (cached != null && cached.expiresAt().isAfter(now.plusSeconds(60))) return cached;
        if (!now.isBefore(retryAt)) {
            retryAt = now.plusSeconds(60);
            try {
                var issued = gateway.issueKey(keys());
                if (!issued.expiresAt().isAfter(Instant.now())) throw KisGateway.invalid();
                cached = issued;
            } catch (ResponseStatusException failure) {
                if (cached == null || !cached.expiresAt().isAfter(Instant.now())) throw failure;
            }
        }
        if (cached == null || !cached.expiresAt().isAfter(Instant.now()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return cached;
    }

    synchronized void reject(KisGateway.Token used) {
        if (cached == used) {
            cached = null;
            retryAt = Instant.MIN;
        }
    }

    @Override public JsonNode quote(KisReadRequest.QuotePage page) { return read(page); }

    <T> T read(KisReadRequest.MarketRead<T> request) {
        for (int attempt = 0; attempt < 2; attempt++) {
            var current = token();
            try {
                return request.read(gateway, keys(), current);
            } catch (KisGateway.TokenRejected invalid) {
                reject(current);
            }
        }
        throw KisGateway.invalid();
    }
}
