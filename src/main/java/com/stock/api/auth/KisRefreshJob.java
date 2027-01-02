package com.stock.api.auth;

import com.stock.api.kis.KisProfiles;
import com.stock.api.kis.KisTokenProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// Disabling proactive token refresh must not disable pending order reconciliation.
@Configuration(proxyBeanMethods = false)
@Profile(KisProfiles.ACCOUNT)
@EnableScheduling
class AccountScheduling {}

@Component
@Profile(KisProfiles.ACCOUNT)
@ConditionalOnProperty(name = "kis.token.refresh.enabled", havingValue = "true", matchIfMissing = true)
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
