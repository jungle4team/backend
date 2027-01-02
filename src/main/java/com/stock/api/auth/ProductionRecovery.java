package com.stock.api.auth;

import com.stock.api.kis.KisProfiles;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Discover outstanding receipts before accepting requests. No dependence on a browser or a new tick. */
@Component
@Profile(KisProfiles.PRODUCTION)
record ProductionRecovery(LiveExecutionRecovery recovery) implements ApplicationRunner {
    @Override public void run(ApplicationArguments args) { recovery.audit(); }

    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    void retry() { recovery.audit(); }
}
