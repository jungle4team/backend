package com.stock.api.kis;

import java.util.function.BooleanSupplier;

/** Internal, opt-in attachment. The account provider owns attached resources until close. */
@FunctionalInterface
public interface KisMarketAttachment {
    void attach(long userId, long accountId, KisMarketProvider provider, String htsId, BooleanSupplier activeAccount);
}
