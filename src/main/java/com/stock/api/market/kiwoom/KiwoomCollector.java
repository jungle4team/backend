package com.stock.api.market.kiwoom;

import com.stock.api.market.candle.CandleHistory;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.quote.QuoteClientProvider;
import com.stock.api.market.quote.QuoteController.MarketCalendar;
import com.stock.api.market.stream.ChartSubscription;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;

/**
 * Implemented by the Windows bridge adapter, never by an HTTP caller.
 * One immutable local view per connection generation. Reconnects and KST day changes must
 * allocate a new positive feedId. Events use that id, Source.LIVE and the subscribed KRX key.
 * Timestamps are backend receipt times, not Windows wall time. IDLE means a confirmed pause
 * in market activity, not a timeout. Opening a tab must not stop or restart collection.
 */
public interface KiwoomCollector {
    enum Phase { DISCONNECTED, RECOVERING, IDLE, STREAMING }
    record Status(long feedId, LocalDate tradingDay, Phase phase, Instant heartbeatAt,
                  Instant lastTradeAt, Instant lastBookAt) {}

    Status status();
    QuoteClientProvider.Client krx(long feedId, String symbol, Clock clock);
    MarketCalendar calendar(long feedId, Clock clock);
    ChartSubscription openChart(long feedId, MarketKey key);
    CandleHistory minutes(long feedId);
}
