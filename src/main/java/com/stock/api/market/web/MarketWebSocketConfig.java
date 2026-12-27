package com.stock.api.market.web;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "market.websocket.enabled", havingValue = "true")
@EnableWebSocket
class MarketWebSocketConfig {
    @Bean
    MarketWebSocket marketWebSocket(MarketAccess access) {
        return new MarketWebSocket(access);
    }

    @Bean
    WebSocketConfigurer marketRoutes(MarketWebSocket handler) {
        return registry -> registry.addHandler(handler, "/ws/market");
    }
}
