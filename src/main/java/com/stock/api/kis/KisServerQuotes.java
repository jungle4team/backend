package com.stock.api.kis;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.stock.api.market.quote.KisQuoteSource;
import com.stock.api.kis.KisGateway.Keys;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** The server's quote-only grant. No personal account, HTS ID, balance or order operation. */
@Component
@ConditionalOnProperty(name = "market.provider", havingValue = "kis", matchIfMissing = true)
@Profile(KisProfiles.ACCOUNT)
public final class KisServerQuotes implements KisQuoteSource.Reads {
    private final KisGateway gateway;
    private final Keys keys;
    private final KisKeyReservations reservations;
    private KisGateway.Token cached;
    private Instant retryAt = Instant.MIN;

    KisServerQuotes(KisGateway gateway, boolean enabled, String key, String secret) {
        this(gateway, enabled, key, secret, "");
    }

    KisServerQuotes(KisGateway gateway, boolean enabled, String key, String secret, String fingerprint) {
        this(gateway, enabled, key, secret, new KisKeyReservations(key, fingerprint));
    }

    @Autowired
    KisServerQuotes(KisGateway gateway, @Value("${market.server.sharing-enabled:false}") boolean enabled,
                    @Value("${market.server.app-key:}") String key, @Value("${market.server.app-secret:}") String secret,
                    KisKeyReservations reservations) {
        this.gateway = gateway;
        this.reservations = reservations;
        keys = enabled && key.matches("[!-~]{1,256}") && secret.matches("[!-~]{1,512}")
                ? new Keys(key, secret) : null;
    }

    boolean isolated() { return enabled() && reservations.collectorConfigured(); }

    boolean enabled() { return keys != null; }

    Keys keys() {
        if (keys == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return keys;
    }

    KisKeyReservations reservations() { return reservations; }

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
