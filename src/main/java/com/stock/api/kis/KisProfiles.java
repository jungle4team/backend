package com.stock.api.kis;

/** Production KIS access requires the authenticated member stack and a dedicated deployment. */
public final class KisProfiles {
    private KisProfiles() {}

    public static final String PRODUCTION =
            "prod & google & !local & !demo & !mock-orders & !order-mock";
    public static final String ACCOUNT = "(local & !prod & !demo) | (" + PRODUCTION + ")";
    public static final String TRADING = "(" + ACCOUNT + ") & !mock-orders & !order-mock";
}
