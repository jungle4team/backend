package com.stock.api.market.quote;

import java.time.LocalDate;
import java.time.LocalTime;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class KrxSessionsTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withPropertyValues("spring.profiles.active=local")
            .withBean(KisQuoteSource.Reads.class, () -> mock(KisQuoteSource.Reads.class))
            .withUserConfiguration(MarketSourceConfiguration.class, KisQuoteSource.class);

    @Test void bindsConfirmedRegularSessionsAndLeavesUnlistedDatesClosed() {
        context.run(app -> {
            var dates = app.getBean(KrxSessions.class).sessions();
            var first = LocalDate.of(2026,12,28);
            for (int i : new int[]{0,1,2,7,8,9}) {
                var hours = dates.get(first.plusDays(i));
                assertEquals(LocalTime.of(i == 7 ? 10 : 9,0), hours.open());
                assertEquals(LocalTime.of(15,30), hours.close());
            }
            for (int i : new int[]{3,4,5,6,-1}) assertFalse(dates.containsKey(first.plusDays(i)));
        });
    }

    @Test void kiwoomBindsTheSameScheduleWithoutAKisQuoteSource() {
        new ApplicationContextRunner()
                .withPropertyValues("spring.profiles.active=prod,google", "market.provider=kiwoom")
                .withUserConfiguration(MarketSourceConfiguration.class, KisQuoteSource.class)
                .run(app -> {
                    assertTrue(app.getBeansOfType(KisQuoteSource.class).isEmpty());
                    var dates = app.getBean(KrxSessions.class).sessions();
                    assertEquals(LocalTime.of(15,30), dates.get(LocalDate.of(2026,12,29)).close());
                    assertFalse(dates.containsKey(LocalDate.of(2026,12,31)));
                });
    }

    @Test void invalidProvidersDoNotSilentlySelectABroker() {
        for (var invalid : new String[]{"market.provider=typo", "trading.broker=kiwoom"})
            context.withPropertyValues(invalid).run(app -> assertNotNull(app.getStartupFailure()));
    }

    @Test void operatorCanShortenAConfirmedSessionWithoutChangingOtherDays() {
        context.withPropertyValues("market.krx.sessions[2026-12-29].close=13:30")
                .run(app -> {
                    var dates = app.getBean(KrxSessions.class).sessions();
                    assertEquals(LocalTime.of(13,30), dates.get(LocalDate.of(2026,12,29)).close());
                    assertEquals(LocalTime.of(15,30), dates.get(LocalDate.of(2026,12,28)).close());
                });
    }
}
