package com.stock.api.market.quote;

import tools.jackson.databind.JsonNode;
import com.stock.api.kis.KisReadRequest;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import java.time.Clock;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.PropertySource;
import org.springframework.stereotype.Component;

/** Bind public market requests to the server grant, independent of the ordering account. */
@Component
@Profile("local & !prod & !demo")
@EnableConfigurationProperties(KrxSessions.class)
@PropertySource("classpath:krx-regular-sessions.properties")
public final class KisQuoteSource {
    @FunctionalInterface public interface Reads {
        JsonNode quote(KisReadRequest.QuotePage page);
    }
    private final Reads reads;
    private final KrxCalendar calendar;

    public KisQuoteSource(Reads reads, KrxSessions sessions) {
        this.reads = reads;
        this.calendar = new KrxCalendar(sessions.sessions().entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().open())));
    }

    public QuoteClientProvider.Client bind(String symbol, Venue venue, Clock clock) {
        if (!StockSymbol.valid(symbol)) throw new IllegalArgumentException();
        return new KisQuotes((endpoint, query) -> reads.quote(
                new KisReadRequest.QuotePage(endpoint, query)), symbol, venue, calendar, clock);
    }
}
