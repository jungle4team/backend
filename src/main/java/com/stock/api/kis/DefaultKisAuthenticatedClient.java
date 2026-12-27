package com.stock.api.kis;

import com.stock.api.auth.KisAccountResolver;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("local & !prod & !demo")
final class DefaultKisAuthenticatedClient implements KisAuthenticatedClient {
    private final KisAccountResolver accounts;
    private final KisVault vault;
    private final KisTokenProvider tokens;
    private final KisGateway gateway;

    DefaultKisAuthenticatedClient(KisAccountResolver accounts, KisVault vault,
                                  KisTokenProvider tokens, KisGateway gateway) {
        this.accounts = accounts;
        this.vault = vault;
        this.tokens = tokens;
        this.gateway = gateway;
    }

    @Override
    public <T> T executeRead(long userId, long accountId, KisReadRequest<T> request) {
        for (int attempt = 0; attempt < 2; attempt++) {
            // 캐시 적중과 재시도 때도 해제된 계좌나 타인 계좌의 인증 정보를 사용하지 않는다.
            var account = accounts.requireOwnedAccount(userId, accountId);
            var input = vault.open(account.owner(), account.sealed());
            var token = tokens.get(userId, accountId, input);
            try {
                return request.execute(new KisReadSession(gateway, input, token));
            } catch (KisGateway.TokenRejected rejected) {
                tokens.reject(userId, input, token);
            }
        }
        throw KisGateway.invalid();
    }
}
