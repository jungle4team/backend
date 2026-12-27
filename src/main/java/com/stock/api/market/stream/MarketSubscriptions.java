package com.stock.api.market.stream;

/** Every caller owns one lease. The last release retires the upstream subscription. */
public interface MarketSubscriptions {
    Lease acquire(SubscriptionKey key);

    interface Lease extends AutoCloseable {
        SubscriptionKey key();

        /** True only for the current approved connection while the lease is held. */
        boolean isCurrent(long generation);

        /** Recheck at consumption time. Recovery or stale quotes must disable matching immediately. */
        boolean canEvaluate(long generation);

        /** Idempotent. Closing one tab must not close another consumer's lease. */
        @Override void close();
    }
}
