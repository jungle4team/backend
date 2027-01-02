package com.stock.api.kis;

import com.stock.api.auth.KisAccountResolver;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@Profile(KisProfiles.ACCOUNT)
final class DefaultKisAuthenticatedClient implements KisAuthenticatedClient {
    private final KisAccountResolver accounts;
    private final KisVault vault;
    private final KisTokenProvider tokens;
    private final KisGateway gateway;
    private final Optional<KisServerQuotes> quotes;
    private final JdbcTemplate db;

    DefaultKisAuthenticatedClient(KisAccountResolver accounts, KisVault vault,
                                  KisTokenProvider tokens, KisGateway gateway, KisServerQuotes quotes) {
        this(accounts, vault, tokens, gateway, Optional.ofNullable(quotes), null);
    }

    @Autowired
    DefaultKisAuthenticatedClient(KisAccountResolver accounts, KisVault vault, KisTokenProvider tokens,
                                  KisGateway gateway, Optional<KisServerQuotes> quotes, JdbcTemplate db) {
        this.db = db;
        this.quotes = quotes;
        this.accounts = accounts;
        this.vault = vault;
        this.tokens = tokens;
        this.gateway = gateway;
    }

    @Override
    public <T> T executeRead(long userId, long accountId, KisReadRequest<T> request) {
        // Older internal callers supply an account. Verify ownership but never use its key for a quote.
        if (request instanceof KisReadRequest.MarketRead<T> market) {
            accounts.requireOwnedAccount(userId, accountId);
            return quotes.orElseThrow(() -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)).read(market);
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            // 캐시 적중과 재시도 때도 해제된 계좌나 타인 계좌의 인증 정보를 사용하지 않는다.
            var account = accounts.requireOwnedAccount(userId, accountId);
            var input = vault.open(account.owner(), account.sealed());
            var token = tokens.get(userId, accountId, input);
            try {
                return request.execute(new KisReadSession(gateway, input, token, db, accountId));
            } catch (KisGateway.TokenRejected rejected) {
                tokens.reject(userId, input, token);
            }
        }
        throw KisGateway.invalid();
    }
}
