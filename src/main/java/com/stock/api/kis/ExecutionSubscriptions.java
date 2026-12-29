package com.stock.api.kis;

import com.stock.api.auth.AccountMarketHandshake.Member;

/** A private subscription may be held by the authenticated notification stream without a chart. */
public interface ExecutionSubscriptions {
    Runnable subscribe(Member member);
}
