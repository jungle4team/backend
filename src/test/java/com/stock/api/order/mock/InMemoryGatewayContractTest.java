package com.stock.api.order.mock;

import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;

class InMemoryGatewayContractTest extends VirtualOrderGatewayContract {
    @Override protected Fixture connect(Balance initial) {
        var zone = ZoneId.of("Asia/Seoul");
        var clock = Clock.fixed(DAY.atTime(9, 0).atZone(zone).toInstant(), zone);
        var mock = new InMemoryMockOrders(clock, Duration.ofSeconds(5));
        mock.seed(initial);
        return new Fixture(mock, mock);
    }
}
