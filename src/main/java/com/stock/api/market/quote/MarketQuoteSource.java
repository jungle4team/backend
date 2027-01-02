package com.stock.api.market.quote;

import com.stock.api.market.model.MarketKey.Venue;
import java.time.Clock;

/** Public market data only. Neither method receives account credentials. */
public interface MarketQuoteSource {
    QuoteClientProvider.Client bind(String symbol, Venue venue, Clock clock);
    QuoteController.MarketCalendar krxCalendar(Clock clock);
}
