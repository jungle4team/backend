package com.stock.api.account;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.databind.json.JsonMapper;

class MockOrderAccountTests {
    @Test void onlyExplicitLocalMockProfileCanLoadFixtures() {
        for (var profiles : new String[][]{{"local"}, {"order-mock"}, {"local", "order-mock", "prod"}}) {
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().setActiveProfiles(profiles);
                context.register(MockOrderAccount.class);
                context.refresh();
                assertTrue(context.getBeansOfType(MockOrderAccount.class).isEmpty());
            }
        }
    }

    @Test void standaloneFixtureHasNoAccountOrCredentialFields() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("local", "order-mock");
            context.register(MockOrderAccount.class);
            context.refresh();
            var provider = context.getBean(MockOrderAccount.class);
            var data = provider.initialSnapshot("005930", 70000);
            assertEquals("MOCK", data.environment());
            assertEquals(BigDecimal.valueOf(800000), data.buyableAmountKrw());
            assertEquals(11, data.buyableQuantity());
            assertEquals(8, data.sellableQuantity());
            assertEquals(0, provider.initialSnapshot("000660", 900000).sellableQuantity());
            assertThrows(IllegalArgumentException.class, () -> provider.initialSnapshot("005930", 0));
            var fields = new JsonMapper().valueToTree(data).propertyNames();
            assertEquals(java.util.Set.of("environment", "symbol", "depositKrw", "heldQuantity",
                    "buyableAmountKrw", "buyableQuantity", "sellableQuantity"), new java.util.HashSet<>(fields));
        }
    }
}
