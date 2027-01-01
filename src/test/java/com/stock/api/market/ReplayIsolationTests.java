package com.stock.api.market;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.stock.api.kis.KisAuthenticatedClient;
import com.stock.api.kis.KisVault;
import com.stock.api.order.guard.JdbcLiveOrderJournal;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = {"spring.flyway.enabled=false", "stock.master.enabled=true",
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/unused"})
@ActiveProfiles({"local", "demo"})
class ReplayIsolationTests {
    @Test void demoCannotOpenLiveAccountsOrRefreshTheStockCatalog(@Autowired ApplicationContext context) {
        assertTrue(context.getBeansOfType(EntityManagerFactory.class).isEmpty());
        assertTrue(context.getBeansOfType(StockMasterJob.class).isEmpty());
        assertTrue(context.getBeansOfType(StockSearchController.class).isEmpty());
        assertTrue(context.getBeansOfType(KisVault.class).isEmpty());
        assertTrue(context.getBeansOfType(KisAuthenticatedClient.class).isEmpty());
        assertTrue(context.getBeansOfType(JdbcLiveOrderJournal.class).isEmpty());
        assertFalse(context.containsBean("brokerAccountController"));
    }
}
