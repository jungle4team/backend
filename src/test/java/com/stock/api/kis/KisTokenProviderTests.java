package com.stock.api.kis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class KisTokenProviderTests {
    private final KisGateway gateway = mock(KisGateway.class);
    private final Clock clock = mock(Clock.class);
    private final Instant now = Instant.parse("2026-12-25T00:00:00Z");
    private final KisCredentials input = new KisCredentials("REAL", "dummy", "secret", "00000000", "01", "hts");

    private KisTokenProvider provider() throws Exception {
        when(clock.instant()).thenReturn(now);
        return new KisTokenProvider(gateway, new MockKisConfig().testVault(new JsonMapper()), clock);
    }

    @Test void concurrentRefreshAndLateRejectionUseFreshToken() throws Exception {
        var tokens = provider();
        var old = new KisGateway.Token("old", now.plusSeconds(600));
        var fresh = new KisGateway.Token("fresh", now.plusSeconds(86400));
        when(gateway.issue(input)).thenReturn(old, fresh);
        assertSame(old, tokens.get(1, 42, input));
        when(clock.instant()).thenReturn(now.plusSeconds(300));
        assertEquals(List.of(42L), tokens.dueAccounts());
        try (var pool = Executors.newFixedThreadPool(4)) {
            var gate = new CyclicBarrier(4);
            Callable<KisGateway.Token> task = () -> {
                gate.await(5, TimeUnit.SECONDS);
                return tokens.get(1, 42, input);
            };
            for (var result : pool.invokeAll(List.of(task, task, task, task))) assertSame(fresh, result.get());
        }
        tokens.reject(1, input, old);
        assertSame(fresh, tokens.get(1, 42, input));
        assertTrue(tokens.dueAccounts().isEmpty());
        verify(gateway, times(2)).issue(input);
        tokens.get(2, 43, input);
        verify(gateway, times(3)).issue(input);
    }

    @Test void delayedRefreshCannotRestoreOldCredentialsAfterReconnect() throws Exception {
        var tokens = provider();
        var updated = new KisCredentials("REAL", "updated", "secret", "00000000", "01", "hts");
        var fresh = new KisGateway.Token("fresh", now.plusSeconds(86400));
        when(gateway.issue(input)).thenReturn(new KisGateway.Token("old", now.plusSeconds(600)));
        when(gateway.issue(updated)).thenReturn(fresh);
        tokens.get(1, 42, input);
        record Reconnected(boolean created, long accountId) implements KisBalanceClient.ConnectionResult {}
        tokens.connect(1, updated, token -> new Reconnected(false, 42));
        assertThrows(ResponseStatusException.class, () -> tokens.get(1, 42, input));
        assertSame(fresh, tokens.get(1, 42, updated));
        verify(gateway, times(1)).issue(input);
    }

    @Test void connectionRetryIsScopedToUserKeyAndSecretAndDoesNotExtendLifetime() throws Exception {
        var tokens = provider();
        var corrected = new KisCredentials("REAL", "dummy", "secret", "00000001", "02", "hts");
        var otherSecret = new KisCredentials("REAL", "dummy", "other", "00000001", "02", "hts");
        var otherKey = new KisCredentials("REAL", "other", "secret", "00000001", "02", "hts");
        when(gateway.issue(any())).thenAnswer(call -> new KisGateway.Token("fixture", now.plusSeconds(600)));
        failValidation(tokens, 1, input);
        when(clock.instant()).thenReturn(now.plusSeconds(59));
        failValidation(tokens, 1, corrected);
        verify(gateway, times(1)).issue(any());
        failValidation(tokens, 2, corrected);
        failValidation(tokens, 1, otherKey);
        failValidation(tokens, 1, otherSecret);
        verify(gateway, times(4)).issue(any());
        when(clock.instant()).thenReturn(now.plusSeconds(60));
        failValidation(tokens, 1, corrected);
        verify(gateway, times(5)).issue(any());
        assertTrue(tokens.dueAccounts().isEmpty());
    }

    private void failValidation(KisTokenProvider tokens, long user, KisCredentials credentials) {
        assertThrows(IllegalArgumentException.class, () -> tokens.connect(user, credentials, token -> {
            throw new IllegalArgumentException("account mismatch");
        }));
    }

    @Test void expiredPendingTokenIsNotReusedByConnectionOrAccountReads() throws Exception {
        var tokens = provider();
        when(gateway.issue(input)).thenReturn(new KisGateway.Token("short", now.plusSeconds(5)),
                new KisGateway.Token("retry", now.plusSeconds(3600)), new KisGateway.Token("read", now.plusSeconds(3600)));
        failValidation(tokens, 1, input);
        when(clock.instant()).thenReturn(now.plusSeconds(5));
        failValidation(tokens, 1, input);
        assertEquals("read", tokens.get(1, 42, input).value());
        verify(gateway, times(3)).issue(input);
    }

    @Test void temporaryFailureBacksOffAndNeverServesExpiredToken() throws Exception {
        var tokens = provider();
        var old = new KisGateway.Token("old", now.plusSeconds(600));
        when(gateway.issue(input)).thenReturn(old)
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        tokens.get(1, 42, input);
        when(clock.instant()).thenReturn(now.plusSeconds(599));
        assertSame(old, tokens.get(1, 42, input));
        assertSame(old, tokens.get(1, 42, input));
        when(clock.instant()).thenReturn(now.plusSeconds(600));
        assertThrows(ResponseStatusException.class, () -> tokens.get(1, 42, input));
        verify(gateway, times(2)).issue(input);
        when(clock.instant()).thenReturn(now.plusSeconds(660));
        assertThrows(ResponseStatusException.class, () -> tokens.get(1, 42, input));
        verify(gateway, times(3)).issue(input);
    }
}
