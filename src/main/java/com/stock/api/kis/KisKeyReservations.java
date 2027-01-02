package com.stock.api.kis;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Enforce key separation even when this JVM has no KIS public quote adapter. */
@Component
@Profile(KisProfiles.ACCOUNT)
final class KisKeyReservations {
    private final String serverKey;
    private final String collectorFingerprint;

    KisKeyReservations(@Value("${market.server.app-key:}") String key,
                       @Value("${market.collector.key-sha256:}") String fingerprint) {
        serverKey = key;
        collectorFingerprint = fingerprint;
        if (!fingerprint.isEmpty() && (!fingerprint.matches("[0-9a-f]{64}") || reservedForCollector(key)))
            throw new IllegalArgumentException("Invalid or overlapping collector key configuration");
    }

    boolean collectorConfigured() { return !collectorFingerprint.isEmpty(); }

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

}
