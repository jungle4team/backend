package com.stock.api.market.quote;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;
import static com.stock.api.market.model.MarketKey.Venue.*;
import static com.stock.api.market.quote.QuoteController.*;
import static com.stock.api.market.quote.QuoteController.Basis.*;
import static com.stock.api.market.quote.MarketContextService.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketContextTest {
    private final OffsetDateTime now = OffsetDateTime.parse("2027-01-05T00:05:00+09:00");
    private final QuoteClientProvider.Client client = mock(QuoteClientProvider.Client.class);
    private final MarketContextService service = new MarketContextService((stock, venue) -> Optional.of(client),
            Clock.fixed(now.toInstant(),now.getOffset()));

    @Test void freshOnlyAndNoSubstitutionAcrossSymbolOrVenue() {
        var today = now.toLocalDate();
        when(client.price()).thenReturn(
                new Price("010140",KRX,ORIGINAL,today,2,null,null,null,null,now.minusSeconds(10)),
                new Price("010140",KRX,ORIGINAL,today.minusDays(1),2,null,null,null,null,now),
                new Price("010140",KRX,ORIGINAL,null,2,null,null,null,null,now),
                new Price("010140",NXT,ORIGINAL,today,2,null,null,null,null,now),
                new Price("005930",KRX,ORIGINAL,today,2,null,null,null,null,now),
                new Price("010140",KRX,ORIGINAL,today,2,null,null,null,null,now.plusSeconds(1)));
        for (var expected : List.of(STALE, STALE, UNDATED, INVALID, INVALID, INVALID)) {
            var result = service.read("010140",KRX,null,ORIGINAL);
            assertEquals(expected,result.status());
            assertNull(result.price());
        }
    }

    @Test void exactDailyCloseWithoutFallbackOrCurrentPriceLookup() {
        var day = now.toLocalDate().minusDays(1);
        var bars = List.of(new Candle(day,10,13,9,12,7));
        when(client.history(Period.DAILY,ADJUSTED,day,day)).thenReturn(
                new History("010140",KRX,Period.DAILY,ADJUSTED,day,day,bars,now),
                new History("010140",KRX,Period.DAILY,ADJUSTED,day,day,bars,now,List.of(day)),
                new History("010140",KRX,Period.DAILY,ORIGINAL,day,day,bars,now),
                new History("010140",KRX,Period.DAILY,ADJUSTED,day,day,List.of(),now));
        var close = service.read("010140",KRX,day,ADJUSTED);
        assertEquals(12L,close.price());
        assertEquals(ADJUSTED,close.basis());
        assertEquals("KRW",close.currency());
        for (var expected : List.of(PROVISIONAL,INVALID,NO_DATA)) {
            var result = service.read("010140",KRX,day,ADJUSTED);
            assertEquals(expected,result.status());
            assertNull(result.price());
        }
        verify(client,never()).price();
    }

    @Test void consentFailuresPropagateAndInvalidParametersDoNotTouchFeed() {
        assertThrows(ResponseStatusException.class,()-> service.read("oops",KRX,null,ORIGINAL));
        assertThrows(ResponseStatusException.class,()-> service.read("010140",KRX,null,ADJUSTED));
        assertThrows(ResponseStatusException.class,()-> service.read("010140",KRX,now.toLocalDate(),ORIGINAL));
        verifyNoInteractions(client);
        when(client.price()).thenThrow(new ResponseStatusException(FORBIDDEN));
        assertEquals(FORBIDDEN,assertThrows(ResponseStatusException.class,
                ()-> service.read("010140",KRX,null,ORIGINAL)).getStatusCode());
    }
}
