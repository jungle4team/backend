package com.stock.api.auth;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.bind.annotation.RestController;

import static org.junit.jupiter.api.Assertions.*;

class TradingProfileTest {
    // Check Spring's profile and property conditions without constructing any broker clients.
    @ParameterizedTest
    @CsvSource({
            "local,              true,  true,  true",
            "local+google,       true,  true,  true",
            "local+google,       false, true,  false",
            "local+mock-orders,  true,  true,  false",
            "local+order-mock,   true,  true,  false",
            "google,             true,  false, false",
            "prod+google,        true,  true,  true",
            "prod+google,        false, true,  false",
            "prod,               true,  false, false",
            "prod+google+demo,   true,  false, false",
            "prod+google+mock-orders, true, false, false",
            "prod+google+order-mock, true, false, false",
            "local+prod+google,  true,  false, false",
            "local+demo,         true,  false, false",
            "demo+mock-orders,   true,  false, false"
    })
    void realAccountAndDispatchControllersRespectProfiles(String profiles, boolean liveEnabled,
                                                         boolean accounts, boolean dispatch) {
        var env = new MockEnvironment().withProperty("orders.live.enabled", Boolean.toString(liveEnabled));
        env.setActiveProfiles(profiles.split("[+]"));
        var scanner = new ClassPathScanningCandidateComponentProvider(false, env);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        var controllers = scanner.findCandidateComponents("com.stock.api").stream()
                .map(bean -> bean.getBeanClassName()).collect(Collectors.toSet());
        assertTrue(controllers.contains(TradingStatusController.class.getName()));
        // #57 enables signup separately from trading, including when only orders are mocked.
        assertEquals(Set.of("local+google", "prod+google", "local+prod+google",
                        "prod+google+mock-orders", "prod+google+order-mock").contains(profiles),
                controllers.contains(SignupController.class.getName()));
        assertEquals(accounts && env.matchesProfiles("google"), controllers.contains(PrivacyController.class.getName()));
        for (String name : List.of("account.AssetChangeController", "account.AssetSnapshotController",
                "analysis.LossLimitController", "analysis.PerformanceReportController", "analysis.PortfolioController",
                "analysis.TargetAverageController", "order.TradingHistoryController", "screener.HoldingScreenController")) {
            assertEquals(accounts, controllers.contains("com.stock.api." + name), name);
        }
        assertEquals(accounts && !env.matchesProfiles("mock-orders"),
                controllers.contains("com.stock.api.analysis.PersonalBuyReasonController"));
        assertEquals(profiles.equals("demo+mock-orders"),
                controllers.contains("com.stock.api.analysis.ReplayBuyReasonController"));
        assertEquals(accounts, controllers.contains(BrokerAccountController.class.getName()));
        assertEquals(accounts, controllers.contains("com.stock.api.account.BalanceController"));
        assertEquals(accounts, controllers.contains("com.stock.api.account.OrderCapacityController"));
        assertEquals(accounts, controllers.contains("com.stock.api.order.OrderHistoryController"));
        assertEquals(dispatch, controllers.contains(LiveOrderController.class.getName()));
        assertEquals(dispatch, controllers.contains(LimitReferenceController.class.getName()));
        assertEquals(dispatch || profiles.equals("prod+google"), controllers.contains(LiveRecoveryController.class.getName()));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void scheduledAccountReadsRequireIndependentOptIns(boolean history, boolean observations) {
        String historyJob = "com.stock.api.order.TradingHistoryJob";
        String lossJob = "com.stock.api.analysis.LossLimitJob";
        var env = new MockEnvironment();
        env.setActiveProfiles("prod", "google");
        if (history) env.setProperty("trade.history.enabled", "true");
        if (observations) env.setProperty("loss.limit.observation.enabled", "true");
        var scanner = new ClassPathScanningCandidateComponentProvider(false, env);
        var jobs = Set.of(historyJob, lossJob);
        scanner.addIncludeFilter((reader, factory) -> jobs.contains(reader.getClassMetadata().getClassName()));
        var enabled = scanner.findCandidateComponents("com.stock.api").stream()
                .map(bean -> bean.getBeanClassName()).collect(Collectors.toSet());
        assertEquals(history, enabled.contains(historyJob));
        assertEquals(observations, enabled.contains(lossJob));
    }
}
