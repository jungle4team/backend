package com.stock.api.market.web;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider.Source;
import com.stock.api.market.stream.SubscriptionKey;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** One route for all chart channels. Scope is the authenticated LIVE account or the server's replay room. */
final class MarketFanout {
    private record Route(Source source, long feedId, MarketKey market) {}
    private final ConcurrentHashMap<Route, Set<ChartTab>> groups = new ConcurrentHashMap<>();

    void join(MarketAccess.Scope scope, MarketKey market, ChartTab tab) {
        groups.compute(new Route(scope.source(), scope.feedId(), market), (key, group) -> {
            if (group == null) group = ConcurrentHashMap.newKeySet();
            group.add(tab);
            return group;
        });
    }

    void leave(MarketAccess.Scope scope, MarketKey market, ChartTab tab) {
        groups.computeIfPresent(new Route(scope.source(), scope.feedId(), market), (key, group) -> {
            group.remove(tab);
            return group.isEmpty() ? null : group;
        });
    }

    // No socket I/O or provider locks here. The tab rechecks selection and authorization at delivery.
    void publish(SubscriptionKey key, Object event) {
        var group = groups.get(new Route(key.source(), key.accountId(), key.market()));
        if (group != null) group.forEach(tab -> tab.offer(key, event));
    }

    int routes() { return groups.size(); }
}
