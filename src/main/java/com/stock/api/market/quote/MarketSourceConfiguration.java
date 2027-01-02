package com.stock.api.market.quote;

import com.stock.api.kis.KisProfiles;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.PropertySource;

@Configuration(proxyBeanMethods = false)
@Profile(KisProfiles.ACCOUNT)
@EnableConfigurationProperties(KrxSessions.class)
@PropertySource("classpath:krx-regular-sessions.properties")
class MarketSourceConfiguration {
    @org.springframework.context.annotation.Bean
    @Profile(KisProfiles.PRODUCTION)
    org.springframework.boot.ApplicationRunner checkKrxSchedule(KrxSessions calendar) {
        return args -> {
            var today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
            var gaps = today.datesUntil(today.plusDays(14))
                    .filter(d -> "UNCONFIGURED".equals(calendar.describe(d))).toList();
            if (!gaps.isEmpty()) org.slf4j.LoggerFactory.getLogger(KrxSessions.class)
                    .warn("KRX timetable missing for {}. Check KRX_CALENDAR_FILE before trading.", gaps);
        };
    }

    MarketSourceConfiguration(@Value("${market.provider:kis}") String provider,
                              @Value("${trading.broker:kis}") String broker) {
        if (!"kis".equalsIgnoreCase(provider) && !"kiwoom".equalsIgnoreCase(provider))
            throw new IllegalStateException("Unsupported market.provider");
        if (!"kis".equalsIgnoreCase(broker))
            throw new IllegalStateException("Unsupported trading.broker");
    }
}
