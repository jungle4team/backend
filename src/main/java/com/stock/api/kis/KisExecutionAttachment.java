package com.stock.api.kis;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.order.execution.KisExecutions.Scope;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.io.IOException;
import java.time.LocalDate;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** The HTS ID and credentials must come from the authenticated real account that owns this private socket. */
@Component
@Profile("local & !prod & !demo")
@ConditionalOnProperty(name = "market.executions.enabled", havingValue = "true")
record KisExecutionAttachment(KisAccountResolver resolver, KisVault vault, KisAuthenticatedClient client,
                              ObjectMapper json, ApplicationEventPublisher events, DataSource database)
        implements KisMarketAttachment {

    @Override public void attach(long userId, long accountId, KisMarketProvider provider,
                                 String htsId, BooleanSupplier activeAccount) {
        var owner = resolver.requireOwnedAccount(userId, accountId);
        var credentials = vault.open(owner.owner(), owner.sealed());
        if (!credentials.htsId().equals(htsId)) throw new SecurityException("Execution identity changed");
        var scope = new Scope(new BrokerAccount(accountId), LocalDate.now(provider.clock()));
        var session = new KisExecutionSession(userId, scope, resolver, vault, client, json, events, database);
        try {
            provider.bindExecutions(credentials, session, activeAccount);
        } catch (RuntimeException failure) {
            try { session.close(); } catch (IOException ignored) {}
            throw failure;
        }
    }
}
