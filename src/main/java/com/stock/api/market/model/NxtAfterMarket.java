package com.stock.api.market.model;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

/** Only the continuous after-market trading window is enabled for live NXT orders. */
public final class NxtAfterMarket {
    public static final LocalTime OPEN = LocalTime.of(15, 40);
    public static final LocalTime CLOSE = LocalTime.of(20, 0);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private NxtAfterMarket() {}

    public static boolean active(LocalTime time) {
        return !time.isBefore(OPEN) && time.isBefore(CLOSE);
    }

    public static boolean active(Instant instant) {
        return active(instant.atZone(SEOUL).toLocalTime());
    }
}
