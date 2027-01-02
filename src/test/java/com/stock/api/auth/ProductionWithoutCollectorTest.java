package com.stock.api.auth;

import com.stock.api.kis.ExecutionSubscriptions;
import com.stock.api.kis.KisOrderChannels;
import com.stock.api.kis.KisServerQuotes;
import com.stock.api.kis.MockKisConfig;
import com.stock.api.market.kiwoom.KiwoomCollector;
import com.stock.api.market.web.MarketAccess;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@org.springframework.test.annotation.DirtiesContext
@ActiveProfiles({"prod", "google"})
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "MARKET_EXECUTIONS_ENABLED=false", "KIS_TOKEN_REFRESH_ENABLED=false", "ASSET_SNAPSHOT_ENABLED=true",
        "orders.live.recovery-initial-delay=3600000"
})
class ProductionWithoutCollectorTest {
    @Test void disablingTokenRefreshDoesNotStopRecovery(@Autowired ApplicationContext context) {
        assertTrue(context.getBeansOfType(KisRefreshJob.class).isEmpty());
        var jobs = context.getBean(org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor.class)
                .getScheduledTasks().stream().map(Object::toString).toList();
        assertTrue(jobs.stream().anyMatch(job -> job.endsWith("ProductionRecovery.retry")), jobs.toString());
        assertTrue(jobs.stream().anyMatch(job -> job.endsWith("LiveExecutionRecovery.scan")), jobs.toString());
    }

    @Test void disabledCollectorNeedsNeitherPublicKisKeysNorUpstreamSocket(
            @Autowired ApplicationContext context, @Autowired MockMvc mvc, @Autowired MockKisConfig.Stub kis)
            throws Exception {
        assertTrue(context.getBeansOfType(KiwoomCollector.class).isEmpty());
        assertTrue(context.getBeansOfType(KisServerQuotes.class).isEmpty());
        assertTrue(context.getBeansOfType(ExecutionSubscriptions.class).isEmpty());
        assertTrue(context.getBeansOfType(KisOrderChannels.class).isEmpty());
        assertTrue(context.containsBean("assetSnapshotJob"));
        assertNotNull(context.getBean(ProductionRecovery.class));
        assertNotNull(context.getBean(MarketAccess.class));
        mvc.perform(get("/api/health/ready")).andExpect(status().isOk());
        mvc.perform(get("/api/health/market")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.data.provider").value("KIWOOM"))
                .andExpect(jsonPath("$.data.feed.state").value("DISABLED"));
        assertTrue(kis.requests.isEmpty());
    }
}
