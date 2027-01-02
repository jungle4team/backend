package com.stock.api.market.model;

/** Observations from the feed, not a trading calendar or an order permission. */
public enum MarketPhase {
    UNKNOWN, PRE_OPEN, REGULAR, AFTER_HOURS, CLOSING, PRE_OPEN_INDICATIVE,
    AFTER_INDICATIVE, INDICATIVE_OR_VI, AFTER_HOURS_INDICATIVE, HALTED
}
