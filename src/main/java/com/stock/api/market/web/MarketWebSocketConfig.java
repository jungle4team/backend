package com.stock.api.market.web;

import com.stock.api.auth.AccountMarketHandshake;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "market.websocket.enabled", havingValue = "true")
@Profile("local & !prod & !demo")
@EnableWebSocket
class MarketWebSocketConfig {
    @Bean
    MarketWebSocket marketWebSocket(MarketAccess access) {
        return new MarketWebSocket(access);
    }

    @Bean
    WebSocketConfigurer marketRoutes(MarketWebSocket handler) {
        var login = new AccountMarketHandshake();
        return registry -> registry.addHandler(handler, "/ws/market")
                .addInterceptors(login).setHandshakeHandler(login);
    }
}
