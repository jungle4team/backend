package com.stock.api.kis;

import com.stock.api.market.stream.LiveMarketHealth;
import com.stock.api.auth.AccountMarketHandshake.Member;
import com.stock.api.auth.AccountSession;
import com.stock.api.market.stream.ChartSubscription.BookState;
import com.stock.api.market.candle.JdbcCandleStore;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KisChartEligibilityTest {
    private static Member member(long user) {
        var member = mock(Member.class);
        when(member.valid()).thenReturn(true);
        when(member.userId()).thenReturn(user);
        return member;
    }

    @Test void rejectedViewerMustResubscribeEvenWhenAnotherMemberHasAFreshBook() throws Exception {
        var gateway = mock(KisGateway.class);
        var grant = new KisServerQuotes(gateway, true, "server", "secret");
        when(gateway.issueKey(grant.keys())).thenReturn(new KisGateway.Token("test", Instant.now().plusSeconds(1800)));
        var client = mock(KisMarketClient.class);
        var uplink = new MockMarketUplink(client);
        var candles = mock(JdbcCandleStore.class);
        when(candles.source()).thenReturn(MarketDataProvider.Source.LIVE);
        try (var access = new KisMarketAccess(grant, client, candles, event -> {}, Optional.empty())) {
            var a = access.authorize(member(11)).orElseThrow();
            var principal = member(12);
            var login = mock(AccountSession.class);
            when(login.userId()).thenReturn(12L);
            when(principal.belongsTo(login)).thenReturn(true);
            var otherLogin = mock(AccountSession.class);
            when(otherLogin.userId()).thenReturn(12L);
            var b = access.authorize(principal).orElseThrow();
            var market = new MarketKey("000660", MarketKey.Venue.KRX, a.tradingDay());
            try (var rejected = a.openChart().apply(market)) {
                uplink.acknowledgeHynix(true);
                assertEquals(BookState.REJECTED, rejected.view().state());
                assertFalse(access.eligible(11, market));
                try (var accepted = b.openChart().apply(market)) {
                    uplink.acknowledgeHynixBook();
                    uplink.trade(101);
                    uplink.book();
                    assertEquals(BookState.READY, accepted.view().state());
                    assertTrue(access.eligible(12, market));
                    assertEquals(101, access.selectedBook(login, market).orElseThrow().book().asks().getFirst().price());
                    assertTrue(access.selectedBook(otherLogin, market).isEmpty());
                    assertTrue(access.selectedBook(login, new MarketKey("000660", MarketKey.Venue.NXT, a.tradingDay())).isEmpty());
                    assertEquals(LiveMarketHealth.ManualStatus.READY, access.manualLimit(12, market));
                    assertEquals(LiveMarketHealth.ManualStatus.WRONG_VIEW, access.manualLimit(11, market));
                    assertEquals(BookState.REJECTED, rejected.view().state());
                    assertTrue(rejected.view().book().isEmpty());
                    assertFalse(access.eligible(11, market), "B's shared book cannot authorize A");

                    uplink.book(0);
                    assertTrue(access.selectedBook(login, market).isEmpty());
                    assertEquals(LiveMarketHealth.ManualStatus.BOOK_EMPTY, access.manualLimit(12, market));
                    assertEquals(LiveMarketHealth.ManualStatus.WRONG_VIEW, access.manualLimit(11, market));
                    assertFalse(access.eligible(12, market));
                    assertTrue(accepted.view().book().isEmpty());
                    uplink.book();
                    assertEquals(LiveMarketHealth.ManualStatus.READY, access.manualLimit(12, market));
                    assertEquals(BookState.READY, rejected.select(market.venue()).state());
                    assertTrue(access.eligible(11, market));
                }
                assertTrue(access.eligible(11, market));
                assertFalse(access.eligible(12, market));
                assertTrue(access.selectedBook(login, market).isEmpty());
                assertEquals(LiveMarketHealth.ManualStatus.WRONG_VIEW, access.manualLimit(12, market));
            }
            assertFalse(access.eligible(11, market));
        }
    }
}
