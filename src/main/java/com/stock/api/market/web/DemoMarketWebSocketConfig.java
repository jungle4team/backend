package com.stock.api.market.web;

import com.stock.api.kis.SyntheticMarket;
import java.security.Principal;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.*;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;

import static com.stock.api.market.stream.MarketDataProvider.KST;

/** Local quote-only simulation. Never expose a shared login, real key or mock-order account. */
@Configuration(proxyBeanMethods = false)
@Profile("demo & !prod & !mock-orders")
@ConditionalOnProperty(name = "market.websocket.enabled", havingValue = "true")
@EnableWebSocket
@EnableScheduling
class DemoMarketWebSocketConfig {
    private record Viewer(UUID id) implements Principal {
        @Override public String getName() { return id.toString(); }
    }

    @Bean SyntheticMarket syntheticMarket(ApplicationEventPublisher events) {
        return new SyntheticMarket(LocalDate.now(KST), events);
    }

    @Bean
    @ConditionalOnProperty(name = "demo.market.autoplay", matchIfMissing = true, havingValue = "true")
    Playback playback(SyntheticMarket market) { return new Playback(market); }

    record Playback(SyntheticMarket market) {
        @Scheduled(fixedDelay = 1000) public void advance() { market.step(); }
    }

    @Bean MarketAccess demoMarketAccess(SyntheticMarket market) {
        return principal -> principal instanceof Viewer ? Optional.of(market.scope()) : Optional.empty();
    }

    @Bean MarketWebSocket demoMarketWebSocket(MarketAccess access) { return new MarketWebSocket(access); }

    @Bean WebSocketConfigurer demoMarketRoutes(MarketWebSocket handler) {
        var handshake = new DefaultHandshakeHandler() {
            @Override protected Principal determineUser(ServerHttpRequest request, WebSocketHandler socket,
                                                        Map<String, Object> attributes) {
                var peer = request.getRemoteAddress();
                var host = request.getURI().getHost();
                if (peer == null || peer.getAddress() == null || !peer.getAddress().isLoopbackAddress()
                        || !("127.0.0.1".equals(host) || "localhost".equals(host))) return null;
                return new Viewer(UUID.randomUUID());
            }
        };
        return registry -> registry.addHandler(handler, "/ws/market").setHandshakeHandler(handshake);
    }
}
