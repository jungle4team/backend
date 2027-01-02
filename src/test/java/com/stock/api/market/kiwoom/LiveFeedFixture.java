package com.stock.api.market.kiwoom;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.quote.*;
import com.stock.api.market.stream.LiveMarketHealth;
import com.stock.api.market.web.MarketAccess;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.*;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** No OCX, external socket or account. Pass synthetic frames through the real protocol decoder and DB. */
public final class LiveFeedFixture implements AutoCloseable {
    private final JdbcTemplate db;
    public static final Instant NOW = Instant.parse("2026-12-30T01:00:03Z");
    public static final Clock CLOCK = Clock.fixed(NOW,ZoneOffset.UTC);
    public static final MarketKey KEY = new MarketKey("010140",MarketKey.Venue.KRX,LocalDate.of(2026,12,30));
    public static final KrxSessions HOURS = new KrxSessions(Map.of(KEY.tradingDay(),
            new KrxSessions.Hours(LocalTime.of(10,0),LocalTime.of(15,30))));
    private final String id = "live:"+UUID.randomUUID();
    private final ObjectMapper json;
    private final KiwoomStore store;
    private final KiwoomMarket market;
    private final KiwoomBridge bridge;
    private final CollectorSocket route;
    private final WebSocketSession socket = mock(WebSocketSession.class);
    private final List<String> replies = new ArrayList<>();
    private long pulse = NOW.minusMillis(500).toEpochMilli()*1000;

    public LiveFeedFixture(JdbcTemplate db, TransactionTemplate tx, ObjectMapper json) throws Exception {
        this.db=db;
        this.json=json;
        store = new KiwoomStore(id,db,tx,json);
        bridge = receiver(CLOCK);
        market = new KiwoomMarket(Optional.of(bridge),true,CLOCK,10000);
        route = new CollectorSocket("fixture","x".repeat(45),bridge,"y".repeat(45));
        when(socket.getAttributes()).thenReturn(new HashMap<>());
        doAnswer(call -> { replies.add(((TextMessage)call.getArgument(0)).getPayload()); return null; })
                .when(socket).sendMessage(any());
        send(Map.of("v",1,"type","HELLO","sessionUs",NOW.minusSeconds(300).toEpochMilli()*1000,
                "source","KIWOOM_LIVE_KRX"),0);
    }

    private KiwoomBridge receiver(Clock clock) {
        return new KiwoomBridge(store,clock,10000,event -> {},new KiwoomTradingDay(HOURS,store));
    }

    public MarketQuoteSource restarted(Clock clock) {
        return new KiwoomMarket(Optional.of(receiver(clock)),true,clock,10000);
    }

    public MarketQuoteSource source() { return market; }
    public MarketAccess access() { return market; }
    public LiveMarketHealth health() { return market; }

    private void send(Map<String,Object> frame, long expected) throws Exception {
        int before = replies.size();
        route.handleMessage(socket,new TextMessage(json.writeValueAsString(frame)));
        assertEquals(before+1,replies.size());
        var reply=json.readTree(replies.getLast());
        assertEquals("ACK",reply.path("type").asString());
        assertEquals(expected,reply.path("ack").asLong());
    }

    public void backfill() throws Exception {
        send(Map.of("v",1,"type","BACKFILL","rows",List.of(KiwoomIngressTest.trade(1,"100001",15880))),1);
    }

    public void tail(boolean first, boolean halt, boolean vi, int age, String phase) throws Exception {
        var rows = first ? List.of(KiwoomIngressTest.trade(2,"100002",15890),KiwoomIngressTest.book(3)) : List.of();
        var op = Map.of("code",phase,"receivedUs",NOW.minusSeconds(phase.equals("3")?3:1).toEpochMilli()*1000);
        var state = Map.of("symbol",KEY.symbol(),"lower",12000,"upper",19000,"observedUs",++pulse-age*1000000L,
                "halted",halt,"viActive",vi);
        send(Map.of("v",1,"type","TAIL","rows",rows,"pulseUs",pulse,"operation",op,"instruments",List.of(state)),3);
    }

    public void close() {
        disconnect();
        for (String table: List.of("kiwoom_batches","kiwoom_cursor","kiwoom_minutes","kiwoom_trading_days"))
            db.update("DELETE FROM "+table+" WHERE collector=?",id);
    }

    public void disconnect() { route.afterConnectionClosed(socket,CloseStatus.NORMAL); }
}
