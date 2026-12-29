package com.stock.api.auth;

import com.stock.api.kis.ExecutionFeedStatus;
import com.stock.api.kis.KisOrderChannels;
import com.stock.api.kis.KisTokenProvider;
import com.stock.api.kis.KisVault;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@Profile("local & !prod & !demo & !mock-orders")
@ConditionalOnProperty(name = "orders.live.enabled", havingValue = "true")
@EnableConfigurationProperties(LiveTradingConfiguration.Settings.class)
class LiveTradingConfiguration {
    @ConfigurationProperties("orders.live")
    record Settings(Duration maxAge, Set<String> refusalCodes) {
        Settings {
            if (maxAge == null) maxAge = Duration.ofSeconds(3);
            if (!maxAge.isPositive() || maxAge.compareTo(Duration.ofSeconds(5)) > 0)
                throw new IllegalArgumentException("Invalid live snapshot lifetime");
            refusalCodes = refusalCodes == null ? Set.of() : Set.copyOf(refusalCodes);
            if (refusalCodes.stream().anyMatch(code -> !code.matches("[A-Z0-9]{1,20}")))
                throw new IllegalArgumentException("Invalid broker refusal code");
        }
    }

    @Bean
    TradingStatusController.Live liveStatus(LiveOrderController.Server server, KisAccountResolver accounts,
                                            Optional<ExecutionFeedStatus> feed) {
        return new TradingStatusController.Live(server.rules(), accounts, feed);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(KisOrderChannels.class)
    KisOrderChannels liveOrderChannels(KisAccountResolver accounts, KisVault vault, KisTokenProvider tokens,
                                       ObjectMapper json, Settings settings) {
        return new KisOrderChannels(accounts, vault, tokens, json, Clock.systemUTC(), settings.refusalCodes());
    }

    @Bean
    @ConditionalOnMissingBean(LiveOrderController.Server.class)
    LiveOrderController.Server liveOrderServer(JdbcTemplate db, KisOrderChannels channels, Settings settings) {
        var clock = Clock.systemUTC();
        return new LiveOrderController.Server(new LiveTradingRules(db, clock), clock, settings.maxAge(), channels);
    }
}
