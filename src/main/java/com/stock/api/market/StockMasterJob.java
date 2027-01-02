package com.stock.api.market;

import com.stock.api.market.KisStockMaster.Market;
import java.io.IOException;
import java.time.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("!demo")
@ConditionalOnProperty(name = "market.provider", havingValue = "kis", matchIfMissing = true)
@EnableScheduling
@ConditionalOnProperty(name = "stock.master.enabled", havingValue = "true", matchIfMissing = true)
class StockMasterJob implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(StockMasterJob.class);
    private final KisStockMaster source;
    private final StockMasterStore store;

    StockMasterJob(KisStockMaster source, StockMasterStore store) {
        this.source = source;
        this.store = store;
    }

    @Override
    public void run(ApplicationArguments args) {
        refresh(true);
    }

    @Scheduled(cron = "${stock.master.cron}", zone = "Asia/Seoul")
    void refresh() {
        refresh(false);
    }

    private synchronized void refresh(boolean startup) {
        var now = ZonedDateTime.now(ZoneId.of("Asia/Seoul"));
        var cutoff = now.toLocalDate().atTime(7, 0).atZone(now.getZone());
        if (now.isBefore(cutoff)) cutoff = cutoff.minusDays(1);
        try {
            if (store.currentSince(cutoff.toInstant())) {
                if (startup) store.refreshEtfs();
                return;
            }
            var kospi = source.download(Market.KOSPI);
            var kosdaq = source.download(Market.KOSDAQ);
            store.replace(kospi, kosdaq);
            log.info("종목 마스터 갱신 완료 KOSPI={} ({}) KOSDAQ={} ({})",
                    kospi.listings().size(), kospi.sourceDate(), kosdaq.listings().size(), kosdaq.sourceDate());
        } catch (IOException | StockMasterStore.RejectedSnapshot e) {
            log.warn("공개 종목 마스터 수신·검증 실패. 기존 목록 유지 ({})", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("종목 마스터 갱신 실패. 기존 목록 유지 ({})", e.getClass().getSimpleName());
        }
    }
}
