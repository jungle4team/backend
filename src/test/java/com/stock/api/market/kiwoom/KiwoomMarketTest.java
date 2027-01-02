package com.stock.api.market.kiwoom;

import com.stock.api.auth.AccountMarketHandshake.Member;
import com.stock.api.market.candle.MinuteCandle;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.quote.QuoteClientProvider;
import com.stock.api.market.quote.QuoteController.MarketCalendar;
import com.stock.api.market.quote.QuoteController.Price;
import com.stock.api.market.stream.ChartSubscription;
import com.stock.api.market.stream.MarketFeedHealth.State;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.market.kiwoom.KiwoomCollector.Phase.*;
import static com.stock.api.market.model.MarketKey.Venue.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KiwoomMarketTest {
    private final Instant now = Instant.parse("2026-12-30T01:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private final LocalDate day = LocalDate.of(2026, 12, 30);
    private final MarketKey key = new MarketKey("005930", KRX, day);
    private final KiwoomCollector bridge = mock(KiwoomCollector.class);
    private final KiwoomMarket market = new KiwoomMarket(Optional.of(bridge), true, clock, 5000);
    private final KiwoomCollector.Status ok = new KiwoomCollector.Status(5, day, STREAMING, now, now, now);

    @Test void absentOrExpiredRiskNeverBecomesSafeWithLongerOrderTimeout() {
        var opened=now.minusSeconds(60);
        var check=new KiwoomLiveChecks(now,java.util.Map.of(key.symbol(),
                new KiwoomLiveChecks.Instrument(now.minusSeconds(3),100,200,false,false)));
        assertEquals(com.stock.api.order.guard.OrderBlock.Reason.RISK_STALE,
                check.reason(key.symbol(),now,Duration.ofSeconds(5),opened));
        assertEquals(com.stock.api.order.guard.OrderBlock.Reason.RISK_UNCONFIRMED,
                check.reason("010140",now,Duration.ofSeconds(5),opened));
    }

    @Test void notInstalledOrDisabledNeverOpensQuotes() {
        var config = new KiwoomConfiguration();
        var disabled = config.kiwoomMarket(Optional.of(bridge), false, false, 5000, false);
        assertEquals(State.DISABLED, disabled.snapshot().state());
        assertThrows(ResponseStatusException.class, () -> disabled.bind("005930", KRX, clock));
        assertEquals(State.NOT_CONFIGURED, config.kiwoomMarket(Optional.empty(), true, true, 5000, false).snapshot().state());
        assertThrows(IllegalStateException.class, () -> config.kiwoomMarket(Optional.empty(), true, false, 5000, false));
        assertThrows(IllegalStateException.class, () -> config.kiwoomMarket(Optional.of(bridge), true, true, 5000, true));
        assertThrows(IllegalArgumentException.class, () -> config.kiwoomMarket(Optional.of(bridge), true, true, 0, false));
        verifyNoInteractions(bridge);
    }

    @Test void heartbeatDoesNotMaskMissingTradesOrBooks() {
        var old = now.minusSeconds(5);
        for (var s : List.of(
                new KiwoomCollector.Status(5, day, STREAMING, old, now, now),
                new KiwoomCollector.Status(5, day, STREAMING, now, old, now),
                new KiwoomCollector.Status(5, day, STREAMING, now, now, old),
                new KiwoomCollector.Status(5, day, STREAMING, now, now.plusSeconds(1), now),
                new KiwoomCollector.Status(5, day.minusDays(1), STREAMING, now, now, now),
                new KiwoomCollector.Status(5, day, STREAMING, now, null, now))) {
            when(bridge.status()).thenReturn(s);
            assertEquals(State.STALE, market.snapshot().state());
            assertThrows(ResponseStatusException.class, () -> market.bind("005930", KRX, clock));
        }
        when(bridge.status()).thenReturn(new KiwoomCollector.Status(5, day, RECOVERING, now, now, now));
        assertEquals(State.RECOVERING, market.snapshot().state());
        when(bridge.status()).thenThrow(new IllegalStateException("upstream"));
        assertEquals(State.DISCONNECTED, market.snapshot().state());
        verify(bridge, never()).krx(anyLong(), anyString(), any());
    }

    @Test void closedSessionStillAllowsVerifiedCalendarWithoutTrades() {
        when(bridge.status()).thenReturn(new KiwoomCollector.Status(5, day, IDLE, now, null, null));
        var calendar = new MarketCalendar(KRX, day, true, null, null, OffsetDateTime.now(clock));
        when(bridge.calendar(5, clock)).thenReturn(calendar);
        assertEquals(State.IDLE, market.snapshot().state());
        assertEquals(calendar, market.krxCalendar(clock));
        when(bridge.calendar(5, clock)).thenReturn(new MarketCalendar(KRX, day.minusDays(1), true, null,
                null, OffsetDateTime.now(clock)));
        assertThrows(ResponseStatusException.class, () -> market.krxCalendar(clock));
    }

    @Test void checksVenueSymbolAndConnectionGenerationAfterRead() {
        when(bridge.status()).thenReturn(ok);
        var quotes = mock(QuoteClientProvider.Client.class);
        when(bridge.krx(5, key.symbol(), clock)).thenReturn(quotes);
        var client = market.bind(key.symbol(), KRX, clock);
        when(quotes.price()).thenReturn(Price.currentOnly("000660", KRX, BigDecimal.TEN),
                Price.currentOnly(key.symbol(), NXT, BigDecimal.TEN),
                Price.currentOnly(key.symbol(), KRX, BigDecimal.TEN));
        assertThrows(ResponseStatusException.class, client::price);
        assertThrows(ResponseStatusException.class, client::price);
        when(bridge.status()).thenReturn(new KiwoomCollector.Status(6, day, STREAMING, now, now, now));
        assertThrows(ResponseStatusException.class, client::price);
    }

    @Test void chartAndHistoryShareTheAuthenticatedFeedUntilRevocation() {
        var member = mock(Member.class);
        when(member.valid()).thenReturn(true);
        when(bridge.status()).thenReturn(ok);
        var chart = mock(ChartSubscription.class);
        when(bridge.openChart(5, key)).thenReturn(chart);
        var candle = new MinuteCandle(key, LocalTime.of(9, 0), 100, 100, 100, 100, 1, MinuteCandle.State.CONFIRMED);
        when(bridge.minutes(5)).thenReturn((k, b, n) -> List.of(candle));
        var scope = market.authorize(member).orElseThrow();
        assertSame(chart, scope.openChart().apply(key));
        assertEquals(List.of(candle), scope.history().before(key, Optional.empty(), 10));
        assertThrows(ResponseStatusException.class,
                () -> scope.history().before(new MarketKey("000660", KRX, day), Optional.empty(), 10));
        when(member.valid()).thenReturn(false);
        assertFalse(scope.authorized().getAsBoolean());
        assertThrows(ResponseStatusException.class, () -> scope.openChart().apply(key));
        assertThrows(ResponseStatusException.class, () -> scope.history().before(key, Optional.empty(), 10));
    }
}
