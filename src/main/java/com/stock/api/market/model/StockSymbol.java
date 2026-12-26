package com.stock.api.market.model;

import java.util.regex.Pattern;

/** Domestic short-code syntax only. Listing, venue and order eligibility are separate checks. */
public final class StockSymbol {
    private static final Pattern FORMAT = Pattern.compile("[0-9A-Z]{6}");

    private StockSymbol() {}

    public static boolean valid(String value) {
        return value != null && FORMAT.matcher(value).matches();
    }
}
