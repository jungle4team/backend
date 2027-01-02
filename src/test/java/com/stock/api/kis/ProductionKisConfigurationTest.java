package com.stock.api.kis;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProductionKisConfigurationTest {
    @Test void productionRequiresAnExplicitProtectedUpstreamForEitherSocket() {
        var env = new org.springframework.mock.env.MockEnvironment();
        env.setActiveProfiles("prod", "google");
        assertNull(KisMarketClient.socketUri(env));
        for (var channel : java.util.List.of("market.websocket.enabled", "market.executions.enabled")) {
            env.setProperty(channel, "true");
            for (var invalid : java.util.List.of("", "ws://example.test", "wss://user@example.test",
                    "wss://example.test?token=private", "wss://example.test:0", "wss://example.test/#test"))
                assertThrows(IllegalStateException.class, () ->
                        KisMarketClient.socketUri(env.withProperty("kis.websocket-uri", invalid)));
            env.setProperty(channel, "false");
        }
        env.setProperty("kis.websocket-uri", "wss://market.example.test:8443/kis");
        assertEquals("market.example.test", KisMarketClient.socketUri(env).getHost());
        env.setActiveProfiles("local");
        assertEquals("ops.koreainvestment.com", KisMarketClient.socketUri(env).getHost());
    }

    @Test void missingIsolationOrDisabledFeedsFailBeforeContactingBroker() {
        var gateway = mock(KisGateway.class);
        var vault = mock(KisVault.class);
        var quotes = new KisServerQuotes(gateway, true, "market", "secret", "a".repeat(64));
        assertThrows(IllegalStateException.class, () ->
                new ProductionAccountConfiguration(new KisVault(new ObjectMapper(), "")));
        when(vault.configured()).thenReturn(true);
        assertDoesNotThrow(() -> new ProductionAccountConfiguration(vault));
        for (var invalid : java.util.List.of(
                new KisServerQuotes(gateway, false, "market", "secret", "a".repeat(64)),
                new KisServerQuotes(gateway, true, "market", "secret"),
                new KisServerQuotes(gateway, true, "", "", "a".repeat(64)))) {
            assertThrows(IllegalStateException.class, () ->
                    new ProductionKisConfiguration(invalid, true, true, false));
        }
        assertThrows(IllegalStateException.class, () -> new ProductionKisConfiguration(quotes, false, true, true));
        assertThrows(IllegalStateException.class, () -> new ProductionKisConfiguration(quotes, true, false, true));
        assertDoesNotThrow(() -> new ProductionKisConfiguration(quotes, true, false, false));
        verifyNoInteractions(gateway);
    }
}
