package com.stock.api.order;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.auth.KisAccountResolver.Binding;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TradingHistoryJobTest {
    @Test void automaticCollectionRequiresExplicitLocalOptInAndExcludesMockProfiles() {
        var context = new ApplicationContextRunner()
                .withBean(KisAccountResolver.class, () -> mock(KisAccountResolver.class))
                .withBean(TradingHistorySync.class, () -> mock(TradingHistorySync.class))
                .withUserConfiguration(TradingHistoryJob.class);
        context.withPropertyValues("spring.profiles.active=local")
                .run(c -> assertThat(c).doesNotHaveBean(TradingHistoryJob.class));
        var enabled = context.withPropertyValues("trade.history.enabled=true");
        enabled.withPropertyValues("spring.profiles.active=local")
                .run(c -> assertThat(c).hasSingleBean(TradingHistoryJob.class));
        for (var profile : List.of("prod", "demo", "order-mock", "mock-orders")) {
            enabled.withPropertyValues("spring.profiles.active=local," + profile)
                    .run(c -> assertThat(c).doesNotHaveBean(TradingHistoryJob.class));
        }
    }

    @Test void delaysOnlyFailingAccountAndClearsBackoffAfterSuccess() {
        var accounts = mock(KisAccountResolver.class);
        var sync = mock(TradingHistorySync.class);
        var first = new Binding(1, 2);
        var other = new Binding(3, 4);
        when(accounts.activeBindings()).thenReturn(List.of(first, other));
        doThrow(new IllegalStateException()).doThrow(new IllegalStateException()).doNothing()
                .when(sync).collectNext(eq(first), any());
        var job = new TradingHistoryJob(accounts, sync);
        var start = Clock.fixed(java.time.Instant.EPOCH, TradingHistorySync.SEOUL);
        for (int minute : new int[]{0, 5, 10, 15, 20}) {
            job.collect(Clock.offset(start, Duration.ofMinutes(minute)));
        }
        verify(sync, times(5)).collectNext(eq(other), any());
        verify(sync, times(4)).collectNext(eq(first), any());
        verify(sync, never()).collectNext(first, Clock.offset(start, Duration.ofMinutes(10)));
    }
}
