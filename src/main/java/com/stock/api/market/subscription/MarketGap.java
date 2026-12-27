package com.stock.api.market.subscription;

import com.stock.api.market.stream.SubscriptionKey;
import java.time.Instant;

/** A transport or recovery gap. An idle symbol with a healthy connection is not a gap. */
public record MarketGap(SubscriptionKey trades, long generation, Instant detectedAt) {}
