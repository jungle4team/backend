package com.stock.api.order;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.kis.KisProfiles;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

@Component
@Profile(KisProfiles.TRADING)
@ConditionalOnProperty(name = "trade.history.enabled", havingValue = "true")
class TradingHistoryJob {
    private record Retry(Instant after, int minutes) {}
    private static final Logger log = LoggerFactory.getLogger(TradingHistoryJob.class);
    private final KisAccountResolver accounts;
    private final TradingHistorySync sync;
    private final Map<Long, Retry> retries = new HashMap<>();

    TradingHistoryJob(KisAccountResolver accounts, TradingHistorySync sync) {
        this.accounts = accounts;
        this.sync = sync;
    }

    @Bean(defaultCandidate = false)
    static ThreadPoolTaskScheduler tradingHistoryScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("trading-history-");
        return scheduler;
    }

    @Scheduled(cron = "0 */5 * * * *", zone = "Asia/Seoul", scheduler = "tradingHistoryScheduler")
    void run() {
        try {
            collect(Clock.systemUTC());
        } catch (RuntimeException e) {
            log.warn("매매 이력 수집 대상 확인 실패 ({})", e.getClass().getSimpleName());
        }
    }

    void collect(Clock clock) {
        var active = accounts.activeBindings();
        retries.keySet().retainAll(active.stream().map(KisAccountResolver.Binding::accountId).collect(Collectors.toSet()));
        for (var owner : active) {
            var retry = retries.get(owner.accountId());
            if (retry != null && clock.instant().isBefore(retry.after())) continue;
            try {
                sync.collectNext(owner, clock);
                retries.remove(owner.accountId());
            } catch (RuntimeException e) {
                int minutes = retry == null ? 5 : Math.min(retry.minutes() * 2, 60);
                retries.put(owner.accountId(), new Retry(clock.instant().plus(Duration.ofMinutes(minutes)), minutes));
                log.warn("매매 이력 수집 실패, {}분 후 재시도 ({})", minutes, e.getClass().getSimpleName());
            }
        }
    }
}
