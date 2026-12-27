package com.stock.api.market.model;

import java.time.LocalDate;
import java.time.LocalTime;

public record TradeTick(String symbol, LocalDate date, LocalTime time, long price,
        long quantity, long cumulativeVolume, long viReferencePrice,
        String operatingCode, String haltCode, String hourCode, String marketCode,
        MarketPhase phase) {}
