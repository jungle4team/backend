package com.stock.api.market.kiwoom;

import com.stock.api.kis.KisProfiles;
import com.stock.api.alert.MarketAlertEngine;
import com.stock.api.market.KiwoomReference;
import java.nio.file.Path;
import com.stock.api.market.quote.KrxSessions;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.config.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods=false)
@Profile(KisProfiles.PRODUCTION)
@ConditionalOnProperty(name="market.provider", havingValue="kiwoom")
class KiwoomIngress {
    @Bean
    @ConditionalOnProperty(name="market.collector.master-file")
    ApplicationRunner seedKiwoomMaster(@Value("${market.collector.master-file}") String path,
                                       @Value("${market.collector.reference:}") String reference,
                                       JdbcTemplate db, TransactionTemplate tx) {
        return args -> KiwoomMaster.seed(Path.of(path),KiwoomReference.load(reference),db,tx);
    }

    @Configuration(proxyBeanMethods=false)
    @Profile(KisProfiles.PRODUCTION)
    @ConditionalOnProperty(name="market.provider",havingValue="kiwoom")
    @EnableWebSocket
    @ConditionalOnProperty(name="market.collector.enabled",havingValue="true")
    @ConditionalOnProperty(name="market.collector.token")
    static class Enabled {
        @Bean
        @ConditionalOnProperty(name="market.collector.tls.enabled", havingValue="true")
        static CollectorTls collectorTls(@Value("${market.collector.tls.address:127.0.0.1}") String address,
                @Value("${market.collector.tls.port:8443}") int port,
                @Value("${market.collector.tls.key-store}") String file,
                @Value("${market.collector.tls.password}") String password) throws java.io.IOException {
            return new CollectorTls(address,port,file,password);
        }

        @Bean KiwoomBridge kiwoomBridge(@Value("${market.collector.id}") String id,
                @Value("${market.collector.timeout-ms:10000}") long timeout, JdbcTemplate db,
                TransactionTemplate tx,ObjectMapper json,ApplicationEventPublisher events, KrxSessions sessions, MarketAlertEngine engine,
                @Value("${market.collector.history-directory:}") String history,
                @Value("${market.collector.live-token:}") String liveToken) {
            Path daily = history.isBlank() ? null : Path.of(history).resolve(liveToken.isEmpty() ? "mock" : "live");
            if (!liveToken.isEmpty()) {
                var store = new KiwoomStore("live:"+id,db,tx,json,daily);
                return new KiwoomBridge(store,Clock.systemUTC(),timeout,events,new KiwoomTradingDay(sessions,store),engine::onFrame);
            }
            return new KiwoomBridge(new KiwoomStore(id,db,tx,json,daily),Clock.systemUTC(),timeout,events);
        }

        @Bean WebSocketConfigurer collectorRoute(@Value("${market.collector.id}") String id,
                @Value("${market.collector.token}") String token, KiwoomBridge bridge,
                @Value("${market.collector.live-token:}") String liveToken) {
            var socket = new CollectorSocket(id,token,bridge,liveToken);
            return registry -> registry.addHandler(socket,CollectorSocket.PATH).addInterceptors(socket);
        }
    }
}
