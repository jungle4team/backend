package com.stock.api.kis;

import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** 토큰은 프로세스 메모리에만 보관한다. 조회 재시도는 인증 클라이언트에서만 처리한다. */
@Component
@Profile("local & !prod")
public class KisTokenProvider {
    private record Entry(KisGateway.Token token, long accountId, Instant nextAttempt, int failures) {}
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();
    private final Object[] locks = new Object[64];
    private final KisGateway gateway;
    private final KisVault vault;
    private final Clock clock;

    @Autowired
    KisTokenProvider(KisGateway gateway, KisVault vault) {
        this(gateway, vault, Clock.systemUTC());
    }

    KisTokenProvider(KisGateway gateway, KisVault vault, Clock clock) {
        this.gateway = gateway;
        this.vault = vault;
        this.clock = clock;
        Arrays.setAll(locks, i -> new Object());
    }

    private Object lock(String ref) {
        return locks[Math.floorMod(ref.hashCode(), locks.length)];
    }

    // 미검증 입력은 DB 커밋 이후에만 캐시에 반영한다.
    <T extends KisBalanceClient.ConnectionResult> T connect(long userId, KisCredentials input,
                                                          Function<KisGateway.Token, T> verifyAndSave) {
        String ref = vault.tokenRef(userId, input);
        synchronized (lock(ref)) {
            Entry current = cache.get(ref);
            var token = valid(current) ? current.token() : issue(input);
            T result;
            try {
                result = verifyAndSave.apply(token);
            } catch (KisGateway.TokenExpired e) {
                cache.remove(ref);
                token = issue(input);
                try {
                    result = verifyAndSave.apply(token);
                } catch (KisGateway.TokenExpired repeated) {
                    throw KisGateway.invalid();
                }
            }
            if (result.created()) cache.put(ref, entry(token, result.accountId()));
            return result;
        }
    }

    KisGateway.Token get(long userId, long accountId, KisCredentials input) {
        String ref = vault.tokenRef(userId, input);
        synchronized (lock(ref)) {
            Entry old = cache.get(ref);
            Instant now = clock.instant();
            if (old != null && old.nextAttempt().isAfter(now)) {
                if (valid(old)) return old.token();
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
            try {
                var token = issue(input);
                cache.put(ref, entry(token, accountId));
                return token;
            } catch (ResponseStatusException e) {
                if (e.getStatusCode() == HttpStatus.FORBIDDEN) {
                    cache.remove(ref);
                    throw e;
                }
                int failures = old == null ? 1 : Math.min(6, old.failures() + 1);
                long delay = Math.max(e.getStatusCode() == HttpStatus.SERVICE_UNAVAILABLE ? 60 : 0, 5L << failures);
                cache.put(ref, new Entry(old == null ? null : old.token(), accountId,
                        now.plusSeconds(delay), failures));
                if (valid(old)) return old.token();
                throw e;
            }
        }
    }

    private KisGateway.Token issue(KisCredentials input) {
        var token = gateway.issue(input);
        if (!token.expiresAt().isAfter(clock.instant())) throw KisGateway.invalid();
        return token;
    }

    private boolean valid(Entry entry) {
        return entry != null && entry.token() != null && entry.token().expiresAt().isAfter(clock.instant());
    }

    private Entry entry(KisGateway.Token token, long accountId) {
        Instant renew = token.expiresAt().minusSeconds(300);
        // 한투가 같은 만료 시각을 돌려줘도 매 요청마다 발급하지 않는다.
        if (!renew.isAfter(clock.instant())) {
            renew = clock.instant().plusSeconds(60);
            if (renew.isAfter(token.expiresAt())) renew = token.expiresAt();
        }
        return new Entry(token, accountId, renew, 0);
    }

    void reject(long userId, KisCredentials input, KisGateway.Token used) {
        String ref = vault.tokenRef(userId, input);
        synchronized (lock(ref)) {
            cache.computeIfPresent(ref, (key, entry) -> entry.token() == used ? null : entry);
        }
    }

    public List<Long> dueAccounts() {
        return cache.values().stream().filter(e -> !e.nextAttempt().isAfter(clock.instant()))
                .map(Entry::accountId).distinct().toList();
    }

    public void evict(long accountId) {
        cache.entrySet().removeIf(entry -> entry.getValue().accountId() == accountId);
    }

    public void refresh(long accountId, KisVault.Owner owner, KisVault.Sealed sealed) {
        get(owner.userId(), accountId, vault.open(owner, sealed));
    }
}
