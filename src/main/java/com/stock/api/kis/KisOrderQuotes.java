package com.stock.api.kis;

import com.stock.api.market.quote.KisQuoteSource;
import com.stock.api.market.quote.KrxSessions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Dedicated server REST grant. Never register it as the public market adapter. */
public record KisOrderQuotes(KisQuoteSource source) {
    @Configuration(proxyBeanMethods = false)
    @Profile(KisProfiles.TRADING)
    @ConditionalOnProperty(name = "market.provider", havingValue = "kiwoom")
    static class Wiring {
        @Bean
        @ConditionalOnProperty(name = "orders.live.enabled", havingValue = "true")
        KisOrderQuotes orderQuotes(KisGateway gateway, KrxSessions sessions, KisKeyReservations reservations,
                @Value("${market.server.app-key:}") String key,
                @Value("${market.server.app-secret:}") String secret) {
            var reads = new KisServerQuotes(gateway, true, key, secret, reservations);
            if (!reads.isolated())
                throw new IllegalStateException("Live orders need an isolated KIS market key and collector fingerprint");
            return new KisOrderQuotes(new KisQuoteSource(reads, sessions));
        }
    }
}
