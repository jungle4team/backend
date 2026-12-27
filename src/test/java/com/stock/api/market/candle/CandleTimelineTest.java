package com.stock.api.market.candle;

import com.stock.api.market.candle.CandleTimeline.*;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.stream.MarketDataProvider.Source;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.stock.api.market.candle.MinuteCandle.State.*;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CandleTimelineTest {
    private final Clock clock = mock(Clock.class);
    private final HistoryRepair loader = mock(HistoryRepair.class);
    private final CandleStore store = mock(CandleStore.class);
    private final LocalTime start = LocalTime.of(9, 0);

    private void at(int seconds) { when(clock.instant()).thenReturn(OPEN.plusSeconds(seconds)); }
    private MinuteCandle row(int minute, long volume) {
        return new MinuteCandle(SAMSUNG, start.plusMinutes(minute), 98, 103, 97, 100, volume, CONFIRMED);
    }

    private CandleTimeline live() {
        when(store.source()).thenReturn(Source.LIVE);
        return new CandleTimeline(SAMSUNG, Source.LIVE, clock, Duration.ofSeconds(2), loader, store);
    }

    @Test void firstBarWaitsForFreshHistoryAndNextContinuousMinuteStaysLocal() {
        var series = live();
        at(61);
        series.accept(trade(35, 100, 10));
        series.advance();
        verifyNoInteractions(loader);
        at(62);
        when(loader.load(SAMSUNG, start, start)).thenReturn(Optional.of(new Repair(List.of(row(0, 6)), 9L)))
                .thenReturn(Optional.of(new Repair(List.of(row(0, 7)), 10L)));
        assertFalse(series.advance());
        verify(store).save(series.preview(start).orElseThrow());
        assertTrue(series.advance());
        verify(store).replace(SAMSUNG, start, start, List.of(row(0, 7)));
        at(122);
        series.accept(trade(70, 101, 11));
        assertTrue(series.advance());
        verify(store).save(new MinuteCandle(SAMSUNG, start.plusMinutes(1), 101, 101, 101, 101, 1, CONFIRMED));
        verify(loader, times(2)).load(any(), any(), any());
    }

    @Test void outageRepairsTruncatedMinuteAndMinutesWithoutTicks() {
        var series = live();
        at(62);
        series.accept(trade(1, 100, 10));
        when(loader.load(SAMSUNG, start, start)).thenReturn(Optional.of(new Repair(List.of(row(0, 7)), 10L)));
        series.advance();
        at(243);
        series.accept(trade(61, 101, 11));
        series.gap(OPEN.plusSeconds(74));
        series.accept(trade(190, 100, 17));
        var bars = List.of(row(1, 2), row(2, 4), row(3, 1));
        when(loader.load(SAMSUNG, start.plusMinutes(1), start.plusMinutes(3)))
                .thenReturn(Optional.of(new Repair(bars, 17L)));
        assertTrue(series.advance());
        verify(store).replace(SAMSUNG, start.plusMinutes(1), start.plusMinutes(3), bars);
    }

    @Test void silenceAloneDoesNotFetchButVolumeJumpIncludesSilentMinutes() {
        var series = live();
        at(62);
        series.accept(trade(1, 100, 10));
        when(loader.load(SAMSUNG, start, start)).thenReturn(Optional.of(new Repair(List.of(row(0, 7)), 10L)));
        series.advance();
        at(182);
        series.advance();
        verify(loader, times(1)).load(any(), any(), any());
        at(242);
        series.accept(trade(184, 100, 17));
        assertFalse(series.advance());
        verify(loader).load(SAMSUNG, start.plusMinutes(1), start.plusMinutes(3));
    }

    @Test void playbackNeverLoadsLiveHistoryOrWritesToLiveStore() {
        when(store.source()).thenReturn(Source.LIVE);
        assertThrows(IllegalArgumentException.class, () ->
                new CandleTimeline(SAMSUNG, Source.REPLAY, clock, Duration.ZERO, loader, store));
        var replay = new ReplayCandles();
        var series = new CandleTimeline(SAMSUNG, Source.REPLAY, clock, Duration.ZERO, loader, replay);
        var key = new SubscriptionKey(42L, SAMSUNG, Channel.TRADE, Source.REPLAY);
        at(60);
        var event = trade(1, 100, 10);
        series.accept(new MarketEvent.Trade(key, 1, event.receivedAt(), LIVE, event.tick()));
        series.advance();
        assertEquals(PROVISIONAL, replay.before(SAMSUNG, Optional.empty(), 1).getFirst().state());
        verifyNoInteractions(loader);
    }
}
