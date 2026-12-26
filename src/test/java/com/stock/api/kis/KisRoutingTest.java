package com.stock.api.kis;

import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.model.TradeTick;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KisRoutingTest {
    private String trade(String symbol) {
        var fields = new String[47];
        Arrays.fill(fields, "0");
        fields[0] = symbol;
        fields[1] = "090001";
        fields[33] = "20261224";
        return String.join("^", fields);
    }

    @Test void splitsMixedBatchAndIgnoresUnsubscribedRows() {
        var control = mock(KisFrames.Receiver.class);
        var one = mock(KisFrames.Receiver.class);
        var two = mock(KisFrames.Receiver.class);
        var routes = Map.of("005930", one, "000660", two);
        KisFrames.route("0|H0STCNT0|003|" + String.join("^", trade("005930"), trade("111111"),
                trade("000660")), control, routes::get);
        verify(one).trade(argThat((TradeTick t) -> t.symbol().equals("005930")));
        verify(two).trade(argThat((TradeTick t) -> t.symbol().equals("000660")));
        verifyNoMoreInteractions(one, two, control);
    }

    @Test void onlyKeylessFailureGoesToConnectionAndUnsubscribeUsesSameSymbol() {
        var control = mock(KisFrames.Receiver.class);
        var one = mock(KisFrames.Receiver.class);
        var routes = Map.of("005930", one);
        KisFrames.route("""
                {"header":{"tr_id":"H0STASP0","tr_key":"005930"},"body":{"rt_cd":"0","msg_cd":"OPSP0000"}}
                """, control, routes::get);
        KisFrames.route("""
                {"header":{"tr_id":"H0STASP0"},"body":{"rt_cd":"1"}}
                """, control, routes::get);
        verify(one).ack(Channel.BOOK, true);
        verify(control).ack(Channel.BOOK, false);
        var json = new ObjectMapper().readTree(KisFrames.subscription("test", "005930", Channel.BOOK, false));
        assertEquals("2", json.at("/header/tr_type").asString());
        assertEquals("005930", json.at("/body/input/tr_key").asString());
    }
}
