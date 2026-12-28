package com.stock.api.auth;

import com.stock.api.kis.KisTokenProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("local & !prod & !demo")
@EnableScheduling
class KisRefreshJob {
    private static final Logger log = LoggerFactory.getLogger(KisRefreshJob.class);
    private final BrokerAccountService accounts;
    private final KisTokenProvider tokens;

    KisRefreshJob(BrokerAccountService accounts, KisTokenProvider tokens) {
        this.accounts = accounts;
        this.tokens = tokens;
    }

    @Scheduled(fixedDelay = 30000, initialDelay = 30000)
    void refresh() {
        for (long accountId : tokens.dueAccounts()) {
            try {
                accounts.refreshToken(accountId);
            } catch (RuntimeException e) {
                log.warn("한투 토큰 갱신 실패 ({})", e.getClass().getSimpleName());
            }
        }
    }
}
