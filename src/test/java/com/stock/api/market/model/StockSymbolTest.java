package com.stock.api.market.model;

import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class StockSymbolTest {
    private final LocalDate day = LocalDate.of(2026, 12, 24);
    private final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    private final Key key = new Key(account, UUID.randomUUID());
    private final Position position = new Position(1, 0, BigDecimal.ONE);

    @ParameterizedTest @ValueSource(strings = {"005930", "0001A0"})
    void acceptsDomesticCodesAcrossQuotesOrdersAndPositions(String symbol) {
        assertEquals(symbol, new MarketKey(symbol, MarketKey.Venue.KRX, day).symbol());
        assertEquals(symbol, new LimitOrder(key, symbol, day, Side.BUY, 100, 1).symbol());
        assertEquals(position, new Balance(account, 100, 0, Map.of(symbol, position)).position(symbol));
    }

    @ParameterizedTest @ValueSource(strings = {"0001A", "0001A00", "0001a0", "0001#0", "0001 0", "０００１００"})
    void rejectsMalformedCodesConsistently(String symbol) {
        assertThrows(IllegalArgumentException.class, () -> new MarketKey(symbol, MarketKey.Venue.KRX, day));
        assertThrows(IllegalArgumentException.class, () -> new LimitOrder(key, symbol, day, Side.BUY, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new Balance(account, 100, 0, Map.of(symbol, position)));
    }
}
