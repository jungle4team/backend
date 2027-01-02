package com.stock.api.market.kiwoom;

import com.stock.api.kis.KisProfiles;
import java.io.IOException;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.config.annotation.*;
import tools.jackson.databind.ObjectMapper;

/** Dedicated, explicitly enabled comparison process. No KiwoomBridge or order authorisation. */
@Configuration(proxyBeanMethods = false)
@Profile(KisProfiles.PRODUCTION)
@ConditionalOnProperty(name = "market.compare.enabled", havingValue = "true")
@EnableWebSocket
class VenueComparisonConfig {
    @Bean
    static CollectorTls comparisonTls(@Value("${market.compare.address:127.0.0.1}") String address,
            @Value("${market.compare.port:9443}") int port,
            @Value("${market.compare.keystore}") String file, @Value("${market.compare.password}") String password,
            @Value("${market.provider}") String provider, @Value("${market.server.sharing-enabled:false}") boolean sharing,
            @Value("${market.collector.enabled:false}") boolean collector,
            @Value("${market.executions.enabled:true}") boolean executions, @Value("${orders.live.enabled:false}") boolean orders)
            throws IOException {
        if (!"kiwoom".equals(provider) || !sharing || collector || executions || orders)
            throw new IllegalStateException("Comparison needs an isolated Kiwoom receiver, sharing enabled and trading disabled");
        return new CollectorTls(address, port, file, password, VenueComparisonSocket.PATH);
    }

    @Bean WebSocketConfigurer comparisonRoute(@Value("${market.compare.id}") String id,
            @Value("${market.compare.token}") String token, @Value("${market.compare.secret}") String secret,
            JdbcTemplate db, TransactionTemplate tx, ObjectMapper json) {
        var auth = new CollectorHandshake(VenueComparisonSocket.PATH, id, token, true, secret);
        var socket = new VenueComparisonSocket(id, db, tx, json, Clock.systemUTC());
        return registry -> registry.addHandler(socket, VenueComparisonSocket.PATH).addInterceptors(auth);
    }
}
