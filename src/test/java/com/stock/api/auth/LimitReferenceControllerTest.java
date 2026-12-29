package com.stock.api.auth;

import com.stock.api.auth.LimitReferenceController.Selection;
import com.stock.api.auth.LimitReferenceController.Window;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.OrderBook;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.market.recovery.MarketRecovery.*;
import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import com.stock.api.order.port.OrderGateway.Side;
import java.time.*;
import java.util.Collections;
import org.junit.jupiter.api.Test;

import static com.stock.api.auth.LimitReferenceController.quote;
import static com.stock.api.market.stream.MarketDataProvider.KST;
import static org.junit.jupiter.api.Assertions.*;

class LimitReferenceControllerTest {
    static final KrxSessions.Hours HOURS = new KrxSessions.Hours(LocalTime.of(9,0), LocalTime.of(15,30));
    static final LocalDate DAY = LocalDate.of(2026,12,24);
    static final Duration AGE = Duration.ofSeconds(3);

    static Instant time(String local) {
        return DAY.atTime(LocalTime.parse(local)).atZone(KST).toInstant();
    }

    static MarketEvent.Book book(MarketKey key, Instant at, long ask, long bid) {
        var phase = key.venue() == Venue.NXT ? MarketPhase.AFTER_HOURS : MarketPhase.REGULAR;
        var book = new OrderBook(key.symbol(), at.atZone(KST).toLocalTime(),
                Collections.nCopies(10, new OrderBook.Level(ask, 10)),
                Collections.nCopies(10, new OrderBook.Level(bid, 10)), 100, 100, 0, 0, 0, "0", "",
                key.venue() == Venue.NXT ? MarketPhase.UNKNOWN : phase);
        return new MarketEvent.Book(new SubscriptionKey(1L, key, Channel.BOOK), 1, at,
                new Status(Connection.CONNECTED, phase, Freshness.FRESH, false), book);
    }

    @Test void resolvesOnlyConfiguredWindowsAndNeverReplacesExplicitVenue() {
        assertNull(Window.resolve(null, time("10:00"), Selection.SESSION));
        assertNull(Window.resolve(HOURS, time("08:59:59"), Selection.SESSION));
        assertEquals(Venue.KRX, Window.resolve(HOURS, time("09:00"), Selection.SESSION).venue());
        assertNull(Window.resolve(HOURS, time("10:00"), Selection.NXT));
        assertNull(Window.resolve(HOURS, time("15:30"), Selection.SESSION));
        assertNull(Window.resolve(HOURS, time("15:39:59"), Selection.SESSION));
        assertEquals(Venue.NXT, Window.resolve(HOURS, time("15:40"), Selection.SESSION).venue());
        assertNull(Window.resolve(HOURS, time("19:00"), Selection.KRX));
        assertNull(Window.resolve(HOURS, time("20:00"), Selection.SESSION));
        var special = new KrxSessions.Hours(LocalTime.of(10,0), LocalTime.of(16,30));
        assertNull(Window.resolve(special, time("17:00"), Selection.SESSION));
    }

    @Test void nxtUsesExchangeTimeAndClipsLifetimeAtClose() {
        var at = time("19:59:59");
        var window = Window.resolve(HOURS, at, Selection.NXT);
        var key = new MarketKey("010140", Venue.NXT, DAY);
        var event = book(key, at, 15850, 15840);
        assertEquals(15850, quote(event, key, Side.BUY, window, at, AGE).price());
        assertEquals(15840, quote(event, key, Side.SELL, window, at, AGE).price());
        assertEquals(time("20:00"), quote(event, key, Side.BUY, window, at, AGE).expires());
        assertNull(quote(event, key, Side.BUY, window, time("20:00"), AGE));
    }

    @Test void staleFutureCrossedEmptyWrongOrReplayBooksNeverSupplyAPrice() {
        var at = time("10:00");
        var window = Window.resolve(HOURS, at, Selection.KRX);
        var key = new MarketKey("010140", Venue.KRX, DAY);
        var event = book(key, at, 15850, 15840);
        assertNull(quote(event, key, Side.BUY, window, at.plusSeconds(3), Duration.ofSeconds(5)));
        assertNull(quote(event, key, Side.BUY, window, at.plusSeconds(1), Duration.ofSeconds(1)));
        assertNull(quote(event, key, Side.BUY, window, at.minusMillis(1), AGE));
        assertNull(quote(book(key, at, 15851, 15840), key, Side.BUY, window, at, AGE));
        assertNull(quote(book(key, at, 15850, 1), key, Side.SELL, window, at, AGE));
        assertNull(quote(book(key, at, 15850, 15860), key, Side.BUY, window, at, AGE));
        assertNull(quote(book(key, at, 15850, 0), key, Side.BUY, window, at, AGE));
        assertNull(quote(event, new MarketKey("005930", Venue.KRX, DAY), Side.BUY, window, at, AGE));
        var replay = new MarketEvent.Book(new SubscriptionKey(1L, key, Channel.BOOK, MarketDataProvider.Source.REPLAY),
                1, at, event.status(), event.book());
        assertNull(quote(replay, key, Side.BUY, window, at, AGE));
    }

    @Test void sameMemberInAnotherLoginCannotUseThisChart() {
        var session = new org.springframework.mock.web.MockHttpSession();
        var login = new AccountSession(1, true);
        session.setAttribute(AccountSession.ATTRIBUTE, login);
        var member = new AccountMarketHandshake.Member(session, login, null);
        assertTrue(member.belongsTo(login));
        assertFalse(member.belongsTo(new AccountSession(1, true)));
        session.invalidate();
        assertFalse(member.belongsTo(login));
    }
}
