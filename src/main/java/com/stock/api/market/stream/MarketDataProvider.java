package com.stock.api.market.stream;

import java.time.Clock;
import java.time.ZoneId;

/** One server-selected feed per authorized scope. Market time must never drive authentication. */
public interface MarketDataProvider extends MarketSubscriptions, AutoCloseable {
    ZoneId KST = ZoneId.of("Asia/Seoul");
    enum Source { LIVE, REPLAY }

    Source source();
    Clock clock();
    @Override void close();
}
