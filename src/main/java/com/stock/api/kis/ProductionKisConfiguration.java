package com.stock.api.kis;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Validate local prerequisites without issuing a token or opening any upstream socket. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "market.provider", havingValue = "kis", matchIfMissing = true)
@Profile(KisProfiles.PRODUCTION)
class ProductionKisConfiguration {
    ProductionKisConfiguration(KisServerQuotes quotes,
                               @Value("${market.websocket.enabled:false}") boolean market,
                               @Value("${market.executions.enabled:false}") boolean executions,
                               @Value("${orders.live.enabled:false}") boolean orders) {
        if (!quotes.isolated())
            throw new IllegalStateException("Production requires isolated market keys and collector fingerprint");
        if (orders && (!market || !executions))
            throw new IllegalStateException("Production dispatch requires market and execution subscriptions");
    }
}
