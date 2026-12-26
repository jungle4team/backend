package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.market.stream.SubscriptionKey;
import java.time.*;
import org.junit.jupiter.api.Test;

import static com.stock.api.market.stream.MarketDataProvider.Source.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketDataProviderTest {
    @Test void sharesLiveConnectionAndRejectsReplayWithoutMakingNetworkCalls() {
        var opener = mock(KisMarketProvider.SessionOpener.class);
        var socket = mock(KisMarketSession.class);
        when(opener.open(eq("005930"), any())).thenReturn(socket);
        try (MarketDataProvider provider = new KisMarketProvider(1, opener, ignored -> {})) {
            var today = new MarketKey("005930", Venue.KRX, LocalDate.now(provider.clock()));
            assertThrows(IllegalArgumentException.class, () -> provider.acquire(
                    new SubscriptionKey(1L, today, Channel.TRADE, REPLAY)));
            verifyNoInteractions(opener);
            var trade = provider.acquire(new SubscriptionKey(1L, today, Channel.TRADE));
            var book = provider.acquire(new SubscriptionKey(1L, today, Channel.BOOK));
            verify(opener, times(1)).open(eq("005930"), any());
            trade.close();
            trade.close();
            verify(socket, never()).close();
            book.close();
            verify(socket).close();
        }
    }
}
