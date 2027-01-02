package com.stock.api.auth;

import com.stock.api.kis.ExecutionFeedStatus;
import com.stock.api.kis.KisOrderChannels;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles({"local", "google"})
@org.springframework.context.annotation.Import({com.stock.api.kis.MockKisConfig.class,
        LiveTradingRulesTest.LocalChannels.class})
@SpringBootTest(properties = {
        "GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=http://127.0.0.1:5174/login/oauth2/code/google",
        "orders.live.enabled=true", "orders.live.recovery-initial-delay=3600000",
        "market.websocket.enabled=true", "market.executions.enabled=true",
        "market.server.sharing-enabled=true", "market.server.app-key=fixture-key",
        "market.server.app-secret=fixture-secret", "stock.master.enabled=false"
})
class LocalWebProfileTest {
    @Test void sameControllersAndPermissionsServeBrowserAndRegularClients(
            @Autowired RequestMappingHandlerMapping mappings, @Autowired LiveOrderController.Server server,
            @Autowired KisOrderChannels channels, @Autowired ExecutionFeedStatus feed) {
        var paths = mappings.getHandlerMethods().entrySet().stream()
                .filter(e -> Set.of(LiveOrderController.class, LiveRecoveryController.class).contains(e.getValue().getBeanType()))
                .flatMap(e -> e.getKey().getPatternValues().stream()).collect(Collectors.toSet());
        String prefix = "/api/accounts/{accountId}/live-orders";
        assertTrue(paths.containsAll(Set.of(prefix + "/drafts", prefix + "/sell-all",
                prefix + "/sell-all/drafts", prefix + "/{id}/submit", prefix + "/{id}")));
        assertInstanceOf(LiveTradingRules.class, server.rules());
        assertSame(channels, server.channels());
        assertEquals(ExecutionFeedStatus.Snapshot.IDLE, feed.snapshot(1, 1));
    }
}
