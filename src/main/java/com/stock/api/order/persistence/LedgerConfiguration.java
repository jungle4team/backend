package com.stock.api.order.persistence;

import com.stock.api.market.candle.JdbcCandleStore;
import com.stock.api.order.guard.JdbcLiveOrderJournal;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Storage only. No broker transport, order sender or scheduler is enabled here. */
@Configuration(proxyBeanMethods = false)
@Profile("!demo")
class LedgerConfiguration {
    @Bean JdbcLiveOrderJournal liveOrderJournal(DataSource source) { return new JdbcLiveOrderJournal(source); }
    @Bean JdbcLiveInbox liveInbox(DataSource source) { return new JdbcLiveInbox(source); }
    @Bean JdbcCandleStore candleStore(DataSource source) { return new JdbcCandleStore(source); }
}
