package com.stock.api.alert;

import com.stock.api.market.model.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static com.stock.api.alert.MarketWatch.*;
import static com.stock.api.alert.VolumeWindow.*;
import static com.stock.api.alert.VolumeWindowTest.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Transactional
class MarketWatchEngineTest {
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    MarketWatchStore store;
    MarketAlertEngine engine;
    long owner;
    private static class FakeClock extends Clock {
        Instant instant = START;
        @Override public ZoneId getZone() { return SEOUL; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant,zone); }
        @Override public Instant instant() { return instant; }
    }
    FakeClock clock = new FakeClock();

    @BeforeEach void init() {
        store=new MarketWatchStore(db,tx);
        engine=new MarketAlertEngine(store,clock);
        owner=db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        db.update("""
                INSERT INTO stocks(market,symbol,name,isin,stock_type) VALUES('KOSPI','005930','삼성전자','KR7005930003','COMMON')
                ON CONFLICT(market,symbol) DO UPDATE SET is_active=true
                """);
    }
    @AfterEach void stop() { engine.close(); }

    MarketWatch watch(Condition c,Long price,Long min) {
        var w=store.create(owner,new Request(null,"005930",MarketKey.Venue.KRX,c,price,
                c==Condition.DROP_PERCENT ? 200000L : null,c==Condition.DROP_PERCENT?BigDecimal.TEN:null,
                min==null ? null:BigDecimal.valueOf(3),min,null,null));
        db.update("UPDATE member_market_watches SET armed_at=? WHERE id=?",java.sql.Timestamp.from(START.minusSeconds(5)),w.id());
        return w;
    }

    void send(Tick tick) { send(tick,tick.exchange()); }

    void send(Tick tick,Instant instant) {
        // In the original tape the PC clock leads/lags the exchange second. Replay against exchange
        // time with synthetic, fresh pulses. Production still rejects input outside the freshness tolerance.
        while(clock.instant.plusSeconds(2).isBefore(instant)) {
            clock.instant=clock.instant.plusSeconds(2);
            engine.onFrame(new MarketAlertEngine.Frame(1,clock.instant,List.of()));
        }
        clock.instant=instant;
        var stamp=tick.exchange().atZone(SEOUL);
        var trade=new TradeTick(tick.symbol(),stamp.toLocalDate(),stamp.toLocalTime(),tick.price(),
                tick.quantity(),tick.cumulative(),0,"3",null,null,"KRX",MarketPhase.REGULAR,null,null);
        engine.onFrame(new MarketAlertEngine.Frame(1,instant,List.of(new MarketAlertEngine.Print(trade,tick.received()))));
        try { engine.processNext(0); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }

    void feed(int i,long price,long qty,long total) {
        Instant time=START.plusSeconds(i);
        send(new Tick("005930",time,time,price,qty,total));
    }

    @Test void samsungReplayCommitsOneNotificationForThreeTimesAndPriceCombination() throws Exception {
        var a=watch(Condition.VOLUME_SPIKE,null,100000000L);
        var b=watch(Condition.AT_OR_ABOVE,176000L,100000000L);
        watch(Condition.AT_OR_BELOW,176000L,100000000L);
        watch(Condition.VOLUME_SPIKE,null,9000000000L);
        Path tape=Path.of("build/kiwoom-1230.zip");
        if (Files.exists(tape)) {
            try(var zip=new ZipFile(tape.toFile())) {
                assertEquals(2409,VolumeReplay.play(zip.getInputStream(zip.getEntry(VolumeReplay.ENTRY)),
                        10,"005930",94600,95201,n->{},this::send));
            }
        } else {
            long sum=0;
            for (int i=0;i<7;i++) feed(i*60,176500,VOLUMES[i],sum+=VOLUMES[i]);
        }
        var hits=store.after(owner,0);
        assertEquals(1,hits.size());
        var notice=hits.getFirst();
        assertEquals(Set.of(a.id(),b.id()),Set.copyOf(notice.alertIds()));
        assertEquals(43944L,notice.volume());
        assertEquals(new BigDecimal("3.1508"),notice.volumeRatio());
        assertEquals(START.plusSeconds(300),notice.minute());
        assertTrue(store.after(owner,notice.id()).isEmpty());
    }

    private void spikeWithServerBehind(Duration behind) {
        watch(Condition.VOLUME_SPIKE,null,0L);
        long sum=0;
        for (int i=0;i<7;i++) {
            var exchange=START.plusSeconds(i*60);
            send(new Tick("005930",exchange,exchange,176500,VOLUMES[i],sum+=VOLUMES[i]),exchange.minus(behind));
        }
    }

    @Test void serverClockSlightlyBehindExchangeKeepsTheBaseline() {
        spikeWithServerBehind(Duration.ofSeconds(1));
        var hits=store.after(owner,0);
        assertEquals(1,hits.size());
        assertEquals(START.plusSeconds(300),hits.getFirst().minute());
    }

    @Test void printsFurtherAheadThanTheToleranceAreRejected() {
        spikeWithServerBehind(Duration.ofMillis(1001));
        assertTrue(store.after(owner,0).isEmpty());
    }

    @Test void volumeCooldownDoesNotHideTargetPriceButStillLimitsTheNextSpike() {
        var spike=watch(Condition.VOLUME_SPIKE,null,0L);
        var target=watch(Condition.AT_OR_ABOVE,180000L,null);
        long sum=0;
        for (int i=0;i<6;i++) feed(i*60,176500,VOLUMES[i],sum+=VOLUMES[i]);
        feed(360,176500,500000,sum+=500000);
        // Closes another spike minute and crosses the target inside the five-minute volume cooldown.
        feed(420,181000,1,sum+1);
        var hits=store.after(owner,0);
        assertEquals(2,hits.size());
        assertEquals(List.of(spike.id()),hits.getFirst().alertIds());
        assertEquals(List.of(target.id()),hits.getLast().alertIds());
        assertNull(hits.getLast().volume());
    }

    @Test void staleOrDisconnectedFrameCannotTriggerAndPreviousMinutesAreLost() {
        watch(Condition.VOLUME_SPIKE,null,0L);
        long sum=0;
        for(int i=0;i<6;i++) feed(i*60,176500,VOLUMES[i],sum+=VOLUMES[i]);
        engine.onFrame(MarketAlertEngine.Frame.offline());
        feed(360,176500,1,sum+1);
        watch(Condition.DROP_PERCENT,null,null);
        send(new Tick("005930",START.plusSeconds(361),START,160000,2,sum+3));
        assertTrue(store.inbox(owner,null).isEmpty());
    }

    @Test void priceDropHonoursCooldownAcrossNewFeedAndPause() {
        var a=watch(Condition.DROP_PERCENT,null,null);
        feed(0,180000,1,1);
        assertEquals(1,store.inbox(owner,null).size());
        engine.onFrame(MarketAlertEngine.Frame.offline());
        feed(29,175000,1,2);
        assertEquals(1,store.inbox(owner,null).size());
        feed(299,190000,1,3);
        feed(300,175000,1,4);
        assertEquals(2,store.inbox(owner,null).size());
        store.change(owner,a.id(),false);
        feed(599,190000,1,5);
        feed(600,175000,1,6);
        assertEquals(2,store.inbox(owner,null).size());
    }

    @Test void removalBetweenEvaluationAndInsertRevokesPermissionEvenAfterReadd() {
        store.create(owner,new Request(Scope.WATCHLIST,null,MarketKey.Venue.KRX,
                Condition.AT_OR_ABOVE,100L,null,null,null,null,null,null));
        assertTrue(store.active().stream().noneMatch(a->a.owner()==owner));
        long id=db.queryForObject("SELECT id FROM stocks WHERE market='KOSPI' AND symbol='005930'",Long.class);
        String add="INSERT INTO watchlists(user_id,stock_id) VALUES (?,?)";
        db.update(add,owner,id);
        var old=store.active().stream().filter(a->a.owner()==owner).toList();
        assertEquals(1,old.size());
        db.update("DELETE FROM watchlists WHERE user_id=? AND stock_id=?",owner,id);
        assertFalse(store.record(owner,old,120,START,null,clock,()->true));
        db.update(add,owner,id);
        assertFalse(store.record(owner,old,120,START,null,clock,()->true));
        var fresh=store.active().stream().filter(a->a.owner()==owner).toList();
        assertTrue(store.record(owner,fresh,120,START,null,clock,()->true));
        assertEquals(1,store.inbox(owner,null).size());
    }

    @Test void expiredQueueAndDisconnectCancelPendingSignals() throws Exception {
        watch(Condition.AT_OR_ABOVE,100L,null);
        var trade=new TradeTick("005930",START.atZone(SEOUL).toLocalDate(),START.atZone(SEOUL).toLocalTime(),
                120,1,1,0,"3",null,null,"KRX",MarketPhase.REGULAR,null,null);
        var frame=new MarketAlertEngine.Frame(2,START,List.of(new MarketAlertEngine.Print(trade,START)));
        engine.onFrame(frame);
        engine.onFrame(MarketAlertEngine.Frame.offline());
        engine.processNext(0);
        engine.onFrame(frame);
        clock.instant=START.plusSeconds(4);
        engine.processNext(0);
        assertTrue(store.inbox(owner,null).isEmpty());
    }
}
