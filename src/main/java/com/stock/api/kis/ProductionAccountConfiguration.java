package com.stock.api.kis;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile(KisProfiles.PRODUCTION)
class ProductionAccountConfiguration {
    ProductionAccountConfiguration(KisVault vault) {
        if (!vault.configured()) throw new IllegalStateException("Production requires a configured KIS account vault");
    }
}
