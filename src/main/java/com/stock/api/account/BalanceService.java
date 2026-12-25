package com.stock.api.account;

import com.stock.api.auth.BrokerAccountService;
import com.stock.api.kis.KisBalanceClient;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class BalanceService {
    public record BalanceResponse(long accountId, String environment, Instant fetchedAt,
                                  BigDecimal depositKrw, List<KisBalanceClient.Holding> holdings) {}

    private final BrokerAccountService accounts;
    private final KisBalanceClient client;

    BalanceService(BrokerAccountService accounts, KisBalanceClient client) {
        this.accounts = accounts;
        this.client = client;
    }

    public BalanceResponse get(long userId, long accountId) {
        var account = accounts.requireOwnedAccount(userId, accountId);
        var result = client.fetch(account.id(), account.owner(), account.sealed());
        return new BalanceResponse(accountId, "MOCK", result.fetchedAt(), result.depositKrw(), result.holdings());
    }
}
