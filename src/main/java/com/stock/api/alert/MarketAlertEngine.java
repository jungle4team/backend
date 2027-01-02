package com.stock.api.alert;

import com.stock.api.kis.KisProfiles;
import com.stock.api.market.model.TradeTick;
import jakarta.annotation.PostConstruct;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import static com.stock.api.alert.VolumeWindow.*;
import static com.stock.api.alert.MarketWatchStore.Armed;

/** Only authenticated live Kiwoom TAIL batches are supplied. No account or order dependency. */
@Component
@Profile(KisProfiles.PRODUCTION)
public final class MarketAlertEngine implements AutoCloseable {
    public record Print(TradeTick tick, Instant received) {}
    public record Frame(long feed, Instant pulse, List<Print> prints) {
        public Frame { prints = List.copyOf(prints); }
        public static Frame offline() { return new Frame(0,Instant.EPOCH,List.of()); }
    }
    private record Work(long epoch, Frame frame) {}
    private static final Logger log = LoggerFactory.getLogger(MarketAlertEngine.class);
    private static final Duration MAX_AGE = Duration.ofSeconds(3);
    // Exchange time has one-second precision and comes from another clock. Dropping a slightly early
    // print would break the cumulative volume chain and discard the whole baseline.
    private static final Duration MAX_AHEAD = Duration.ofSeconds(1);
    private final MarketWatchStore store;
    private final Clock clock;
    private final BlockingQueue<Work> queue = new ArrayBlockingQueue<>(128);
    private final Thread worker;
    private final AtomicLong epoch = new AtomicLong();
    private volatile Frame latest = Frame.offline();
    private final Map<String,VolumeWindow> windows = new HashMap<>();
    private final Map<String,List<Armed>> watches = new HashMap<>();
    private final Set<Armed> held = new HashSet<>();
    private long activeEpoch = -1, revision = -1;
    private Instant refreshAt = Instant.MIN;
    private final LongAdder processed = new LongAdder();
    private final LongAdder delayMs = new LongAdder(), notifications = new LongAdder();
    private long reportAt = System.nanoTime();

    @Autowired MarketAlertEngine(MarketWatchStore store) { this(store,Clock.systemUTC()); }
    MarketAlertEngine(MarketWatchStore store,Clock clock) {
        this.store=store;
        this.clock=clock;
        this.worker=Thread.ofPlatform().daemon().name("market-watch-evaluator").unstarted(this::run);
    }
    @PostConstruct void start() { worker.start(); }

    private static boolean recent(Instant time,Instant now) {
        return !time.isAfter(now) && time.isAfter(now.minus(MAX_AGE));
    }

    private static boolean timely(Instant time,Instant now) {
        return !time.isAfter(now.plus(MAX_AHEAD)) && time.isAfter(now.minus(MAX_AGE));
    }

    // Never block the market or order threads. Reset the whole baseline if any batch was lost.
    public synchronized void onFrame(Frame f) {
        Instant now=clock.instant();
        if (f.feed()<=0 || !recent(f.pulse(),now)) {
            invalidate();
            return;
        }
        if (f.feed()!=latest.feed() || !recent(latest.pulse(),now)) invalidate();
        latest=f;
        if (!f.prints().isEmpty() && !queue.offer(new Work(epoch.get(),f))) invalidate();
    }

    private synchronized void invalidate() {
        epoch.incrementAndGet();
        latest=Frame.offline();
        queue.clear();
    }

    private void run() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                processNext(1000);
                report();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException error) {
                invalidate();
                log.warn("Market alert baseline reset ({})",error.getClass().getSimpleName());
            }
        }
    }

    void processNext(long timeoutMillis) throws InterruptedException {
        var work=queue.poll(timeoutMillis,TimeUnit.MILLISECONDS);
        if (work!=null) evaluate(work);
    }

    private void report() {
        long now=System.nanoTime();
        if (now-reportAt<1_000_000_000L) return;
        long ticks=processed.sumThenReset(), count=notifications.sumThenReset();
        long delay=delayMs.sumThenReset();
        if (ticks!=0 || count!=0 || !queue.isEmpty())
            log.info("market-watch ticksPerSecond={} receiveToAlertMs={} queueBatches={}",
                    Math.round(ticks*1e9/(now-reportAt)),count==0?"-":Long.toString(delay/count),queue.size());
        reportAt=now;
    }

    private void refresh() {
        long version=store.revision();
        if (version==revision && clock.instant().isBefore(refreshAt)) return;
        var rows=store.active();
        watches.clear();
        for (var a:rows) watches.computeIfAbsent(a.symbol(),k->new ArrayList<>()).add(a);
        held.retainAll(new HashSet<>(rows));
        revision=version;
        refreshAt=clock.instant().plusSeconds(30);
    }

    private boolean fresh(Work w,Tick tick) {
        var now=clock.instant();
        return epoch.get()==w.epoch && latest.feed()==w.frame.feed()
                && recent(latest.pulse(),now) && recent(w.frame.pulse(),now)
                && timely(tick.received(),now) && timely(tick.exchange(),now);
    }

    private void evaluate(Work work) {
        if (work.epoch!=epoch.get()) return;
        if (activeEpoch!=work.epoch) {
            windows.clear();
            held.clear();
            activeEpoch=work.epoch;
        }
        refresh();
        for (var print:work.frame.prints()) {
            if (epoch.get()!=work.epoch) return;
            var t=print.tick();
            var tick=new Tick(t.symbol(),t.date().atTime(t.time()).atZone(SEOUL).toInstant(),
                    print.received(),t.price(),t.quantity(),t.cumulativeVolume());
            processed.increment();
            if (t.phase()!=com.stock.api.market.model.MarketPhase.REGULAR || !fresh(work,tick)) {
                windows.remove(tick.symbol());
                continue;
            }
            var window=windows.computeIfAbsent(tick.symbol(),k->new VolumeWindow());
            if (window.obsolete(tick)) continue;
            var bar=window.accept(tick);
            var rules=watches.get(tick.symbol());
            if (rules==null) continue;
            if (bar!=null && timely(bar.minute().plusSeconds(60),clock.instant()))
                fire(work,tick,bar,rules);
            fire(work,tick,null,rules);
        }
    }

    private void fire(Work work,Tick tick,Bar bar,List<Armed> rules) {
        long price=bar==null?tick.price():bar.close();
        var minute=bar==null?tick.exchange().truncatedTo(java.time.temporal.ChronoUnit.MINUTES):bar.minute();
        Map<Long,List<Armed>> matches=null;
        for (var rule:rules) {
            if ((rule.watch().volumeMultiple()!=null)!=(bar!=null) ||
                    rule.since().isAfter(bar==null?tick.received():minute)) continue;
            if (!rule.watch().matches(price,bar)) { held.remove(rule); continue; }
            if (bar==null && !held.add(rule)) continue;
            if (matches==null) matches=new HashMap<>();
            matches.computeIfAbsent(rule.owner(),k->new ArrayList<>()).add(rule);
        }
        if (matches==null) return;
        for (var entry:matches.entrySet()) {
            if (!fresh(work,tick)) return;
            if (store.record(entry.getKey(),entry.getValue(),price,minute,bar,clock,
                    ()->fresh(work,tick) && (bar==null || timely(minute.plusSeconds(60),clock.instant())))) {
                notifications.increment();
                delayMs.add(Duration.between(tick.received(),clock.instant()).toMillis());
            }
        }
    }

    @Override public void close() {
        invalidate();
        worker.interrupt();
        try { worker.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
