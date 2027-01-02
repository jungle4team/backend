package com.stock.api.account;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.market.quote.MarketQuoteSource;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.kis.KisProfiles;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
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
@ConditionalOnProperty(name = "asset.snapshot.enabled", havingValue = "true")
class AssetSnapshotJob {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Logger log = LoggerFactory.getLogger(AssetSnapshotJob.class);
    private final KrxSessions sessions;
    private final MarketQuoteSource quotes;
    private final KisAccountResolver accounts;
    private final BalanceService balances;
    private final AssetSnapshotStore snapshots;
    private LocalDate scheduleWarningDay;

    AssetSnapshotJob(KrxSessions sessions, MarketQuoteSource quotes, KisAccountResolver accounts,
                     BalanceService balances, AssetSnapshotStore snapshots) {
        this.sessions = sessions;
        this.quotes = quotes;
        this.accounts = accounts;
        this.balances = balances;
        this.snapshots = snapshots;
    }

    // 여러 계좌의 순차 조회가 토큰 갱신 등 다른 예약 작업을 막지 않게 한다.
    @Bean(defaultCandidate = false)
    static ThreadPoolTaskScheduler assetSnapshotScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("asset-snapshot-");
        return scheduler;
    }

    @Scheduled(cron = "0 */5 * * * *", zone = "Asia/Seoul", scheduler = "assetSnapshotScheduler")
    void run() {
        try {
            capture(Clock.systemUTC());
        } catch (RuntimeException e) {
            log.warn("장마감 저장 대상 조회 실패 ({})", e.getClass().getSimpleName());
        }
    }

    void capture(Clock clock) {
        var now = clock.instant();
        var day = now.atZone(SEOUL).toLocalDate();
        var hours = sessions.sessions().get(day);
        if (hours == null) {
            if (!day.equals(scheduleWarningDay) && sessions.sessions().keySet().stream().noneMatch(d -> d.isAfter(day))) {
                log.warn("장마감 저장 중단. KRX 정규장 시간표에 오늘 이후 일정이 없음 day={}", day);
                scheduleWarningDay = day;
            }
            return;
        }
        var close = day.atTime(hours.close()).atZone(SEOUL).toInstant();
        var start = close.plus(Duration.ofMinutes(5));
        var end = close.plus(Duration.ofMinutes(30));
        if (now.isBefore(start) || !now.isBefore(end)) return;

        var captured = snapshots.capturedAccounts(day);
        var pending = accounts.activeBindings().stream()
                .filter(binding -> !captured.contains(binding.accountId())).toList();
        if (pending.isEmpty() || !clock.instant().isBefore(end)) return;

        // 선택한 시세 공급자의 거래일 근거를 한 번만 확인한다. 실패하면 다음 예약 시점까지 잔고 조회를 보류한다.
        try {
            var calendar = quotes.krxCalendar(clock);
            if (calendar == null || calendar.venue() != Venue.KRX
                    || !day.equals(calendar.date()) || calendar.openDay() == null
                    || calendar.fetchedAt() == null || calendar.fetchedAt().toInstant().isAfter(clock.instant())
                    || !day.equals(calendar.fetchedAt().atZoneSameInstant(SEOUL).toLocalDate())) {
                log.warn("장마감 거래일 미확인 day={}", day);
                return;
            }
            if (!calendar.openDay()) return;
        } catch (RuntimeException e) {
            log.warn("장마감 거래일 조회 실패 day={} ({})", day, e.getClass().getSimpleName());
            return;
        }

        for (var binding : pending) {
            try {
                var requested = clock.instant();
                if (!requested.isBefore(end)) break;
                var balance = balances.get(binding.userId(), binding.accountId());
                var fetched = balance.fetchedAt();
                if (fetched.isBefore(requested) || fetched.isAfter(clock.instant()) || !fetched.isBefore(end)) {
                    log.warn("장마감 조회 시각 범위 초과 day={}", day);
                    continue;
                }
                snapshots.save(binding.accountId(), day, balance);
            } catch (RuntimeException e) {
                log.warn("장마감 계좌 저장 실패 day={} ({})", day, e.getClass().getSimpleName());
            }
        }
    }
}
