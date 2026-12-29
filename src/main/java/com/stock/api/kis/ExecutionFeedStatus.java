package com.stock.api.kis;

/** Snapshot of an existing private subscription. Never opens or refreshes a socket. */
@FunctionalInterface
public interface ExecutionFeedStatus {
    boolean connected(long userId, long accountId);
}
