package com.stock.api.market.quote;

import com.stock.api.kis.KisAuthenticatedClient;
import com.stock.api.kis.KisReadRequest;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.PropertySource;
import org.springframework.stereotype.Component;

/** Share only exchange dates. All instrument reads retain the requesting owner's account. */
@Component
@Profile("local & !prod & !demo")
@EnableConfigurationProperties(KrxSessions.class)
@PropertySource("classpath:krx-regular-sessions.properties")
public final class KisQuoteSource {
    private final KisAuthenticatedClient reads;
    private final KrxCalendar calendar;

    public KisQuoteSource(KisAuthenticatedClient reads, KrxSessions sessions) {
        this.reads = reads;
        this.calendar = new KrxCalendar(sessions.sessions().entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().open())));
    }

    public QuoteClientProvider.Client bind(long user, long account, String symbol, Venue venue, Clock clock) {
        if (!StockSymbol.valid(symbol)) throw new IllegalArgumentException();
        return new KisQuotes(transport(user, account), symbol, venue, calendar, clock);
    }

    public QuoteController.MarketCalendar krxCalendar(long user, long account, Clock clock) {
        return KisQuotes.calendar(transport(user, account), calendar,
                OffsetDateTime.ofInstant(clock.instant(), ZoneId.of("Asia/Seoul")));
    }

    private KisQuotes.Transport transport(long user, long account) {
        if (user <= 0 || account <= 0) throw new IllegalArgumentException();
        return (endpoint, query) -> reads.executeRead(user, account, new KisReadRequest.QuotePage(endpoint, query));
    }
}
