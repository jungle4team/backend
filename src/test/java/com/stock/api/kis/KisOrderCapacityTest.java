package com.stock.api.kis;

import com.stock.api.kis.KisReadRequest.*;
import com.stock.api.market.model.MarketKey;
import com.stock.api.order.port.AccountReader.Capacity;
import com.stock.api.order.port.OrderGateway.Side;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KisOrderCapacityTest {
    private final KisAuthenticatedClient client = mock(KisAuthenticatedClient.class);
    private final InstantSource clock = InstantSource.fixed(Instant.EPOCH);
    private final MarketKey key = new MarketKey("010140", MarketKey.Venue.KRX, LocalDate.of(2026, 12, 28));
    private final KisOrderCapacity accounts = new KisOrderCapacity(client, clock);
    private final CashQuote market = quote(19900, 0, 20000, 20600);
    private final CashQuote limit = quote(19900, 1, 20000, 15160);

    private CashQuote quote(long amount, long quantity, long cash, long unit) {
        return new CashQuote(BigDecimal.valueOf(amount), quantity, BigDecimal.valueOf(cash), unit);
    }

    private Capacity check(CashQuote m, CashQuote l) {
        when(client.executeRead(1L, 2L, new ManualCashQuotes("010140", 15160))).thenReturn(new CashQuotes(m, l));
        return accounts.requireManualBuyCapacity(1L, 2L, key, 15160, 20600);
    }

    @Test void ceilingExceedsAvailableCashButReviewedLimitIsCovered() {
        assertEquals(new Capacity(BigDecimal.valueOf(19900), 1, 0, Instant.EPOCH), check(market, limit));
    }

    @Test void reviewedLimitUsesActualQuantityAndFloorsEachCashCeiling() {
        var marketFour = quote(90000, 4, 90000, 20600);
        var limitFive = quote(90000, 5, 90000, 15160);
        assertEquals(5, check(marketFour, limitFive).maxBuyQuantity());
        assertEquals(3, check(marketFour, quote(90000, 3, 90000, 15160)).maxBuyQuantity());
        assertEquals(2, check(quote(90000, 2, 45479, 20600), limitFive).maxBuyQuantity());
        assertEquals(2, check(marketFour, quote(45479, 5, 90000, 15160)).maxBuyQuantity());
        assertEquals(3, check(marketFour, quote(90000, 5, 45480, 15160)).maxBuyQuantity());
    }

    @Test void rejectUnexplainedZeroOrUnconfirmedLimit() {
        assertEquals(0, check(quote(19900, 0, 20000, 20500), limit).maxBuyQuantity());
        assertEquals(0, check(quote(20600, 0, 21000, 20600), limit).maxBuyQuantity());
        assertEquals(0, check(market, quote(19900, 0, 20000, 15160)).maxBuyQuantity());
        assertEquals(0, check(market, quote(19900, 1, 20000, 15150)).maxBuyQuantity());
    }

    @Test void rejectIfEitherCashOrNoCreditAmountIsTooLowInEitherResponse() {
        assertEquals(0, check(quote(15159, 0, 20000, 20600), limit).maxBuyQuantity());
        assertEquals(0, check(quote(19900, 0, 15159, 20600), limit).maxBuyQuantity());
        assertEquals(0, check(market, quote(15159, 1, 20000, 15160)).maxBuyQuantity());
        assertEquals(0, check(market, quote(19900, 1, 15159, 15160)).maxBuyQuantity());
    }

    @Test void ordinaryOrdersKeepTheMarketQuantityCap() {
        var amount = BigDecimal.valueOf(19900);
        when(client.executeRead(1L, 2L, new BuyableAmount("010140", 15160L)))
                .thenReturn(new BuyingPower("010140", amount, 0, new LimitReference(15160, amount, 1)));
        assertEquals(0, accounts.requireOwnedCapacity(1L, 2L, key, 15160, Side.BUY).maxBuyQuantity());
        var nxt = new MarketKey(key.symbol(), MarketKey.Venue.NXT, key.tradingDay());
        assertEquals(0, accounts.requireOwnedCapacity(1L, 2L, nxt, 15160, Side.BUY).maxBuyQuantity());
    }

    @Test void nxtReviewedBuyRequiresBothCashCoverageAndExactLimit() {
        var nxt = new MarketKey(key.symbol(), MarketKey.Venue.NXT, key.tradingDay());
        var read = new ManualCashQuotes(key.symbol(), 15160);
        when(client.executeRead(1L, 2L, read)).thenReturn(new CashQuotes(market, limit),
                new CashQuotes(market, quote(19900, 1, 15159, 15160)),
                new CashQuotes(market, quote(19900, 1, 20000, 15150)));
        assertEquals(1, accounts.requireManualBuyCapacity(1L, 2L, nxt, 15160, 20600).maxBuyQuantity());
        assertEquals(0, accounts.requireManualBuyCapacity(1L, 2L, nxt, 15160, 20600).maxBuyQuantity());
        assertEquals(0, accounts.requireManualBuyCapacity(1L, 2L, nxt, 15160, 20600).maxBuyQuantity());
    }

    @Test void integratedQuoteIsNeverAnOrderVenue() {
        var other = new MarketKey(key.symbol(), MarketKey.Venue.INTEGRATED, key.tradingDay());
        assertThrows(IllegalArgumentException.class, () -> accounts.requireManualBuyCapacity(1L, 2L, other, 15160, 20600));
        assertThrows(IllegalArgumentException.class, () -> accounts.requireOwnedCapacity(1L, 2L, other, 15160, Side.SELL));
        verifyNoInteractions(client);
    }
}
