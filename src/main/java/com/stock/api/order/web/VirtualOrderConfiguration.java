package com.stock.api.order.web;

import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.persistence.JdbcOrderJournal;
import com.stock.api.order.port.OrderGateway;
import com.stock.api.order.port.VirtualBalanceReader;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** No default owner, account, credentials, market permission or live-order fallback. */
@Configuration(proxyBeanMethods = false)
@Profile(ReplayConfiguration.PROFILE)
public class VirtualOrderConfiguration {
    @Bean
    VirtualOrderService virtualOrderService(VirtualOrderService.Access access, MarketDataProvider feed,
            DataSource source, OrderGateway gateway, VirtualBalanceReader balances, ApplicationEventPublisher events) {
        return new VirtualOrderService(access, Clock.systemUTC(), feed.clock(), new JdbcOrderJournal(source),
                gateway, balances, events::publishEvent);
    }

    @Bean
    VirtualVoiceDrafts virtualVoiceDrafts(VirtualOrderService service) {
        return terms -> VirtualOrderController.View.of(service.draft(terms));
    }
}
