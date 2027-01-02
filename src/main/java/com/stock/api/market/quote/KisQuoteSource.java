package com.stock.api.market.quote;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.stock.api.kis.KisProfiles;
import tools.jackson.databind.JsonNode;
import com.stock.api.kis.KisReadRequest;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Bind public market requests to the server grant, independent of the ordering account. */
@Component
@ConditionalOnProperty(name = "market.provider", havingValue = "kis", matchIfMissing = true)
@Profile(KisProfiles.ACCOUNT)
public final class KisQuoteSource implements MarketQuoteSource {
    @FunctionalInterface public interface Reads {
        JsonNode quote(KisReadRequest.QuotePage page);
    }
    private final KisQuotes.Transport transport;
    private final KrxCalendar calendar;

    public KisQuoteSource(Reads reads, KrxSessions sessions) {
        this.transport = (endpoint, query) -> reads.quote(new KisReadRequest.QuotePage(endpoint, query));
        this.calendar = new KrxCalendar(sessions.sessions().entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().open())));
    }

    public QuoteClientProvider.Client bind(String symbol, Venue venue, Clock clock) {
        if (!StockSymbol.valid(symbol)) throw new IllegalArgumentException();
        return new KisQuotes(transport, symbol, venue, calendar, clock);
    }

    public QuoteController.MarketCalendar krxCalendar(Clock clock) {
        return KisQuotes.calendar(transport, calendar,
                OffsetDateTime.ofInstant(clock.instant(), ZoneId.of("Asia/Seoul")));
    }
}
