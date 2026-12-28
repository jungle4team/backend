package com.stock.api.market.quote;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Exchange-confirmed times by Seoul date. An open-day flag never implies a particular opening time. */
@ConfigurationProperties("market.krx")
public record KrxSessions(Map<LocalDate, Hours> sessions) {
    public KrxSessions {
        sessions = sessions == null ? Map.of() : Map.copyOf(sessions);
    }

    public record Hours(LocalTime open, LocalTime close) {
        public Hours {
            if (open == null || close == null || !open.isBefore(close))
                throw new IllegalArgumentException("Invalid regular trading window");
        }
    }
}
