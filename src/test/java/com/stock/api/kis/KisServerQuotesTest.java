package com.stock.api.kis;

import java.time.Instant;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KisServerQuotesTest {
    @Test void collectorCannotBeUsedForServerQuotesOrPersonalRest() {
        var gateway = mock(KisGateway.class);
        String hash = "075b8061999d019eaac2e532c27cb0bfdab590be7d25cabde6ddf048ccaf24b8";
        assertThrows(IllegalArgumentException.class,
                () -> new KisServerQuotes(gateway, true, "collector-fixture", "secret", hash));
        assertThrows(IllegalArgumentException.class,
                () -> new KisServerQuotes(gateway, true, "quotes", "secret", "broken"));
        var grant = new KisServerQuotes(gateway, true, "quotes", "secret", hash);
        assertFalse(grant.reservations().reserved("separate"));
        var tokens = new KisTokenProvider(gateway, mock(KisVault.class), grant.reservations());
        var input = new KisCredentials("REAL", "collector-fixture", "secret", "00123456", "01", "hts");
        assertThrows(ResponseStatusException.class, () -> tokens.get(1, 2, input));
        assertThrows(ResponseStatusException.class, () -> tokens.connect(1, input, x -> null));
        verifyNoInteractions(gateway);
    }

    @Test void disabledOrMissingServerGrantNeverFallsBack() {
        var gateway = mock(KisGateway.class);
        for (var grant : java.util.List.of(new KisServerQuotes(gateway, false, "key", "secret"),
                new KisServerQuotes(gateway, true, "", "secret"))) {
            var member = mock(com.stock.api.auth.AccountMarketHandshake.Member.class);
            when(member.valid()).thenReturn(true);
            var notices = mock(KisPrivateExecutions.class);
            try (var access = new KisMarketAccess(grant, null, null, null, java.util.Optional.of(notices))) {
                assertTrue(access.authorize(member).isEmpty());
                verifyNoInteractions(notices);
            }
            assertThrows(ResponseStatusException.class, grant::keys);
            assertThrows(ResponseStatusException.class, grant::token);
        }
        verifyNoInteractions(gateway);
    }

    @Test void concurrentReadsShareTokenAndTheKeyCannotAuthorizePersonalAccounts() {
        var gateway = mock(KisGateway.class);
        var grant = new KisServerQuotes(gateway, true, "server", "secret");
        var token = new KisGateway.Token("test", Instant.now().plusSeconds(1800));
        when(gateway.issueKey(grant.keys())).thenReturn(token);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = java.util.stream.IntStream.range(0, 96)
                    .mapToObj(i -> CompletableFuture.supplyAsync(grant::token, pool)).toList();
            for (var result : results) assertSame(token, result.join());
        }
        verify(gateway).issueKey(grant.keys());
        var personal = new KisTokenProvider(gateway, mock(KisVault.class), grant.reservations());
        var input = new KisCredentials("REAL", "server", "secret", "00123456", "01", "hts");
        assertThrows(ResponseStatusException.class, () -> personal.get(1, 2, input));
        assertThrows(ResponseStatusException.class, () -> personal.connect(1, input, t -> null));
        verifyNoMoreInteractions(gateway);
    }
}
