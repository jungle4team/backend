package com.stock.api.market.kiwoom;

import com.stock.api.kis.KisProfiles;
import java.time.Clock;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile(KisProfiles.ACCOUNT)
@ConditionalOnProperty(name = "market.provider", havingValue = "kiwoom")
class KiwoomConfiguration {
    @Value("${market.websocket.enabled:false}") private boolean charts;
    @Value("${market.executions.enabled:false}") private boolean executions;

    @Bean KiwoomMarket kiwoomMarket(Optional<KiwoomCollector> bridge,
                                    @Value("${market.collector.enabled:false}") boolean enabled,
                                    @Value("${market.server.sharing-enabled:false}") boolean sharing,
                                    @Value("${market.collector.timeout-ms:10000}") long timeoutMs,
                                    @Value("${orders.live.enabled:false}") boolean orders) {
        if (enabled && !sharing)
            throw new IllegalStateException("Collector distribution requires explicit market sharing approval");
        if (orders && (!enabled || !charts || !executions
                || !(bridge.orElse(null) instanceof KiwoomBridge receiver) || !receiver.real()))
            throw new IllegalStateException("Dispatch requires the live Kiwoom receiver, charts and KIS execution subscriptions");
        return new KiwoomMarket(bridge, enabled, Clock.systemUTC(), timeoutMs);
    }
}
