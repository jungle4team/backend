package com.stock.api.kis;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import java.math.BigDecimal;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KisVenueTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final KisFrames.Receiver sink = mock(KisFrames.Receiver.class);

    @Test void strengthBelongsToEachTradeAndAnInvalidIndicatorDoesNotLoseTicks() {
        for (var tr : new String[]{"H0STCNT0", "H0NXCNT0", "H0UNCNT0"}) {
            var f = new String[47];
            Arrays.fill(f, "0");
            f[0] = "005930"; f[1] = "090100"; f[2] = "100"; f[33] = "20261224";
            var rows = new java.util.StringJoiner("^");
            for (String value : new String[]{" 105.08 ", "0.00", "", "-1", "NaN", "87.21"}) {
                f[18] = value;
                rows.add(String.join("^", f));
            }
            var target = mock(KisFrames.Receiver.class);
            KisFrames.routeMarkets("0|" + tr + "|006|" + rows, sink, route -> target);
            var sequence = inOrder(target);
            sequence.verify(target).trade(argThat(t -> new BigDecimal("105.08").equals(t.tradeStrengthPercent())));
            sequence.verify(target).trade(argThat(t -> t.tradeStrengthPercent() != null
                    && t.tradeStrengthPercent().signum() == 0));
            sequence.verify(target, times(3)).trade(argThat(t -> t.price() == 100 && t.tradeStrengthPercent() == null));
            sequence.verify(target).trade(argThat(t -> new BigDecimal("87.21").equals(t.tradeStrengthPercent())));
        }
    }

    @Test void allSixSubscriptionsAndAcknowledgementsRoundTripThroughTheVenueKey() {
        for (var venue : Venue.values()) for (var channel : Channel.values()) {
            var key = new KisFrames.Route("005930", venue, channel);
            var input = JSON.readTree(KisFrames.subscription("fake", key, true)).at("/body/input");
            var prefix = switch (venue) { case KRX -> "ST"; case NXT -> "NX"; case INTEGRATED -> "UN"; };
            var tr = "H0" + prefix + (channel == Channel.TRADE ? "CNT0" : "ASP0");
            assertEquals(tr, input.path("tr_id").asString());
            var ack = """
                    {"header":{"tr_id":"%s","tr_key":"005930"},"body":{"rt_cd":"0","msg_cd":"OPSP0000"}}
                    """.formatted(tr);
            var target = mock(KisFrames.Receiver.class);
            KisFrames.routeMarkets(ack, sink, route -> key.equals(route) ? target : null);
            KisFrames.routeMarkets(ack.replace("OPSP0000", "OPSP0001"), sink,
                    route -> key.equals(route) ? target : null);
            verify(target).ack(channel, true);
            verify(target).released(channel);
        }
    }

    @Test void handlesVenueSpecificBookWidthsWithoutReadingTheNextRowOrInventingAPhase() {
        for (int width : new int[]{62, 63, 65, 66}) {
            var venue = width == 63 ? Venue.KRX : width == 66 ? Venue.INTEGRATED : Venue.NXT;
            var tr = switch (venue) { case KRX -> "H0STASP0"; case NXT -> "H0NXASP0"; case INTEGRATED -> "H0UNASP0"; };
            var f = new String[width];
            Arrays.fill(f, "0");
            f[0] = "005930"; f[1] = "090100"; f[3] = "101"; f[13] = "99";
            if (width > 62) f[62] = "2";
            var row = String.join("^", f);
            var target = mock(KisFrames.Receiver.class);
            KisFrames.routeMarkets("0|" + tr + "|002|" + row + "^" + row + "^", sink, r -> {
                assertEquals(new KisFrames.Route("005930", venue, Channel.BOOK), r);
                return target;
            });
            verify(target, times(2)).book(argThat(b -> b.hasBothSides() && b.phase() ==
                    (venue == Venue.KRX ? MarketPhase.REGULAR : MarketPhase.UNKNOWN)));
        }
        assertThrows(IllegalArgumentException.class, () ->
                KisFrames.routeMarkets("0|H0NXASP0|001|005930^090001", sink, r -> sink));
    }
}
