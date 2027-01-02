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
@Profile(KisProfiles.ACCOUNT)
public class KisTokenProvider {
    private record Entry(KisGateway.Token token, long accountId, Instant nextAttempt, int failures) {}
    private record Pending(KisGateway.Token token, Instant reuseUntil) {
        boolean validAt(Instant now) {
            return now.isBefore(reuseUntil) && now.isBefore(token.expiresAt());
        }
    }
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();
    private final Object[] locks = new Object[64];
    private final KisGateway gateway;
    private final KisVault vault;
    private final Clock clock;
    private final java.util.function.Predicate<String> reserved;

    @Autowired
    KisTokenProvider(KisGateway gateway, KisVault vault, KisKeyReservations reservations) {
        this(gateway, vault, Clock.systemUTC(), reservations::reserved);
    }

    KisTokenProvider(KisGateway gateway, KisVault vault, Clock clock) {
        this(gateway, vault, clock, key -> false);
    }

    private KisTokenProvider(KisGateway gateway, KisVault vault, Clock clock, java.util.function.Predicate<String> reserved) {
        this.reserved = reserved;
        this.gateway = gateway;
        this.vault = vault;
        this.clock = clock;
        Arrays.setAll(locks, i -> new Object());
    }

    // 앱키가 바뀌어도 같은 계좌의 재연결과 갱신은 직렬화한다.
    private Object lock(long userId, KisCredentials input) {
        return locks[Math.floorMod(Arrays.hashCode(vault.fingerprint(userId, input)), locks.length)];
    }

    // 발급 직후 60초 동안 연결 검증에만 사용한다. 일반 조회와 갱신은 이 캐시를 읽지 않는다.
    private KisGateway.Token connectionToken(String key, KisCredentials input) {
        return pending.compute(key, (ignored, previous) -> {
            if (previous != null && previous.validAt(clock.instant())) return previous;
            return new Pending(issue(input), clock.instant().plusSeconds(60));
        }).token();
    }

    private void forgetPending(String key, KisGateway.Token used) {
        pending.computeIfPresent(key, (ignored, value) -> value.token() == used ? null : value);
    }

    <T extends KisBalanceClient.ConnectionResult> T connect(long userId, KisCredentials input,
                                                          Function<KisGateway.Token, T> verifyAndSave) {
        if (reserved.test(input.appKey())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        String ref = vault.tokenRef(userId, input);
        String key = vault.connectionRef(userId, input);
        synchronized (lock(userId, input)) {
            for (int attempt = 0; attempt < 2; attempt++) {
                Entry current = cache.get(ref);
                var token = valid(current) ? current.token() : connectionToken(key, input);
                try {
                    T result = verifyAndSave.apply(token);
                    if (!result.created()) evict(result.accountId());
                    cache.put(ref, entry(token, result.accountId()));
                    forgetPending(key, token);
                    return result;
                } catch (KisGateway.TokenRejected e) {
                    forgetPending(key, token);
                    reject(userId, input, token);
                }
            }
            throw KisGateway.invalid();
        }
    }

    KisGateway.Token get(long userId, long accountId, KisCredentials input) {
        if (reserved.test(input.appKey())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        String ref = vault.tokenRef(userId, input);
        synchronized (lock(userId, input)) {
            Entry old = cache.get(ref);
            // 재연결 직전 DB에서 읽은 이전 키로 대기하던 조회·갱신이 캐시를 다시 채우지 않게 한다.
            if (old == null && cache.values().stream().anyMatch(e -> e.accountId() == accountId)) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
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
        synchronized (lock(userId, input)) {
            cache.computeIfPresent(ref, (key, entry) -> entry.token() == used ? null : entry);
        }
    }

    public List<Long> dueAccounts() {
        pending.values().removeIf(value -> !value.validAt(clock.instant()));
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
