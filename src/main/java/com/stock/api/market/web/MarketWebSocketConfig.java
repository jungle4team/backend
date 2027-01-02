package com.stock.api.market.web;

import com.stock.api.kis.KisProfiles;
import com.stock.api.auth.AccountMarketHandshake;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "market.websocket.enabled", havingValue = "true")
@Profile(KisProfiles.ACCOUNT)
@EnableWebSocket
class MarketWebSocketConfig {
    @Bean
    MarketWebSocket marketWebSocket(MarketAccess access,
            @Value("${market.websocket.ping-seconds:30}") int pingSeconds) {
        return new MarketWebSocket(access, pingSeconds);
    }

    @Bean
    WebSocketConfigurer marketRoutes(MarketWebSocket handler) {
        var login = new AccountMarketHandshake();
        return registry -> registry.addHandler(handler, "/ws/market")
                .addInterceptors(login).setHandshakeHandler(login);
    }
}
