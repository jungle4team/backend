package com.stock.api.market.kiwoom;

import com.stock.api.alert.MarketAlertEngine;
import com.stock.api.market.candle.CandleHistory;
import com.stock.api.order.guard.OrderBlock;
import com.stock.api.market.model.*;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.quote.QuoteClientProvider;
import com.stock.api.market.quote.QuoteController.*;
import com.stock.api.market.quote.QuoteController.Period;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.stream.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static com.stock.api.market.stream.MarketDataProvider.KST;

/** One authenticated writer, many independent tabs. Replays only affect durable history. */
final class KiwoomBridge implements KiwoomCollector {
    private final java.util.function.Consumer<MarketAlertEngine.Frame> watches;
    private final KiwoomStore store;
    private final Clock clock;
    private final long ttl;
    private final ApplicationEventPublisher events;
    // Publish the tick and FID 14 atomically. Late or replayed frames cannot update only one side.
    private record Print(MarketEvent.Trade event, String cumulativeValue) {
        Long tradingValueKrw() {
            if (cumulativeValue == null || cumulativeValue.isBlank()) return null;
            try {
                long millions = Long.parseLong(cumulativeValue);
                return millions < 0 ? null : Math.multiplyExact(millions, 1_000_000L);
            } catch (NumberFormatException | ArithmeticException invalid) {
                return null;
            }
        }
    }
    private final KiwoomListedShares shares;
    private final Map<String,Print> trades = new ConcurrentHashMap<>();
    private final Map<String,MarketEvent.Book> books = new ConcurrentHashMap<>();
    private volatile Status status = new Status(0,null,Phase.DISCONNECTED,null,null,null);
    private volatile Operation operation;
    private KiwoomStore.Cursor cursor;
    private boolean tail;
    private final KiwoomTradingDay days;
    private volatile KiwoomLiveChecks checks;
    private volatile long revision;
    private boolean witnessed;
    private final Map<String,KiwoomLiveChecks.Instrument> riskWatermark = new HashMap<>();

    record Operation(String code, long receivedUs) {
        MarketPhase phase() {
            return switch (code) {
                case "0" -> MarketPhase.PRE_OPEN;
                case "2" -> MarketPhase.CLOSING;
                case "3" -> MarketPhase.REGULAR;
                case "4","8","9" -> MarketPhase.AFTER_HOURS;
                default -> MarketPhase.UNKNOWN;
            };
        }
    }

    KiwoomBridge(KiwoomStore store, Clock clock, long ttl, ApplicationEventPublisher events) {
        this(store,clock,ttl,events,null);
    }

    KiwoomBridge(KiwoomStore store, Clock clock, long ttl, ApplicationEventPublisher events, KiwoomTradingDay days) {
        this(store,clock,ttl,events,days,ignored -> {});
    }

    KiwoomBridge(KiwoomStore store, Clock clock, long ttl, ApplicationEventPublisher events,
                 KiwoomTradingDay days, java.util.function.Consumer<MarketAlertEngine.Frame> watches) {
        this.watches=watches;
        this.days=days;
        this.store=store;
        this.shares = new KiwoomListedShares(store.history.directory());
        this.clock=clock;
        this.ttl=ttl;
        this.events=events;
    }

    @Override public Status status() { return status; }

    synchronized KiwoomStore.Cursor connect(long session) {
        if (session < 1_000_000_000_000_000L || KiwoomRow.instant(session).isAfter(clock.instant().plusSeconds(3)))
            throw new IllegalArgumentException();
        cursor = store.connect(session);
        reset(Phase.RECOVERING);
        return cursor;
    }

    private void reset(Phase phase) {
        status = new Status(cursor.feed(),cursor.day(),phase,null,null,null);
        checks = null;
        witnessed = false;
        riskWatermark.clear();
        if (real()) watches.accept(MarketAlertEngine.Frame.offline());
        tail = false;
        operation = null;
        trades.clear();
        books.clear();
    }

    synchronized void disconnect(long feed) {
        if (cursor != null && cursor.feed()==feed) {
            reset(Phase.DISCONNECTED);
            cursor = null;
        }
    }

    boolean real() { return days != null; }

    long accept(long feed, boolean live, List<List<String>> data, Operation incoming) {
        return accept(feed,live,data,incoming,null);
    }

    synchronized long accept(long feed, boolean live, List<List<String>> data, Operation incoming,
                             KiwoomLiveChecks controls) {
        if (cursor==null || feed!=cursor.feed() || (tail && !live) || data.size()>512)
            throw new IllegalStateException();
        var now = clock.instant();
        var day = cursor.day();
        if (live && !day.equals(now.atZone(KST).toLocalDate())) throw new IllegalArgumentException();
        if (incoming != null) {
            if (!live) throw new IllegalArgumentException();
            var at = KiwoomRow.instant(incoming.receivedUs());
            if (!incoming.code().matches("[0-9A-Za-z]") || !at.atZone(KST).toLocalDate().equals(day)
                    || at.isAfter(now.plusSeconds(3))) throw new IllegalArgumentException();
            if (operation != null && operation.receivedUs()>=incoming.receivedUs()) {
                if (real() && !operation.equals(incoming)) throw new IllegalArgumentException();
                if (!real()) incoming=null;
            }
        }
        if (real() && live) {
            if (controls == null) throw new IllegalArgumentException();
            controls.validate(now,day,incoming,checks);
        } else if (controls!=null) throw new IllegalArgumentException();
        var current = incoming==null ? operation : incoming;
        var phase = current==null ? MarketPhase.UNKNOWN : current.phase();
        var code = current==null ? null : current.code();
        var rows = new ArrayList<KiwoomRow>();
        for (var fields : data) {
            var row = KiwoomRow.parse(fields,day,now,phase,code);
            if (!rows.isEmpty() && row.seq()!=rows.getLast().seq()+1) throw new IllegalArgumentException();
            rows.add(row);
        }
        // Never let a submit see a partially applied frame or wait for JDBC under its send permit.
        revision++;
        try {
            long ack = apply(feed,live,rows,current,phase,now,day,controls);
            checks = controls == null ? null : controls.monotonic(riskWatermark);
            return ack;
        } catch (RuntimeException failure) {
            if (real()) watches.accept(MarketAlertEngine.Frame.offline());
            checks = null;
            throw failure;
        } finally {
            revision++;
        }
    }

    private long apply(long feed, boolean live, List<KiwoomRow> rows, Operation current,
                       MarketPhase phase, Instant now, LocalDate day, KiwoomLiveChecks controls) {
        var age = Duration.ofMillis(Math.min(3000,ttl));
        boolean observe = !witnessed && controls != null && controls.pulse().isAfter(now.minus(age))
                && phase == MarketPhase.REGULAR;
        var commit = store.append(cursor,rows,added -> {
            if (observe) days.observe(cursor,added,now,age,current);
        });
        if (observe && commit.added().stream().anyMatch(row -> row.trade()!=null))
            witnessed = Boolean.TRUE.equals(days.calendar(clock).openDay());
        operation = current;
        tail = live;
        if (!live) {
            status = new Status(feed,day,Phase.RECOVERING,now,null,null);
            return commit.ack();
        }
        var heartbeat = clock.instant();
        var lastTrade = status.lastTradeAt();
        var lastBook = status.lastBookAt();
        record Updated(MarketKey key, LocalTime minute) {}
        var changed = new HashSet<Updated>();
        var health = new MarketRecovery.Status(MarketRecovery.Connection.CONNECTED,phase,
                MarketRecovery.Freshness.FRESH,false);
        for (var row : commit.added()) {
            if (row.trade()==null && row.book()==null) continue;
            var exchanged = day.atTime(row.time()).atZone(KST).toInstant();
            if (!recent(row.received(),heartbeat) || !recent(exchanged,heartbeat)) continue;
            var key = new MarketKey(row.symbol(),Venue.KRX,day);
            if (row.trade()!=null) {
                var previous = latestTrade(row.symbol());
                if (previous!=null && (row.time().isBefore(previous.tick().time())
                        || row.trade().cumulativeVolume()<previous.tick().cumulativeVolume())) continue;
                var trade = new MarketEvent.Trade(new SubscriptionKey(feed,key,Channel.TRADE),feed,heartbeat,health,row.trade());
                trades.put(row.symbol(),new Print(trade,row.cumulativeValue()));
                lastTrade = heartbeat;
                changed.add(new Updated(key, row.time().withSecond(0)));
                events.publishEvent(trade);
            } else {
                var previous = books.get(row.symbol());
                if (previous!=null && row.time().isBefore(previous.book().time())) continue;
                var book = new MarketEvent.Book(new SubscriptionKey(feed,key,Channel.BOOK),feed,heartbeat,health,row.book());
                books.put(row.symbol(),book);
                lastBook = heartbeat;
                events.publishEvent(book);
            }
        }
        for (var bar : commit.bars()) {
            if (changed.contains(new Updated(bar.market(),bar.start())))
                events.publishEvent(new MarketCandle(new SubscriptionKey(feed,bar.market(),Channel.TRADE),feed,heartbeat,bar));
        }
        boolean idle = phase==MarketPhase.PRE_OPEN || phase==MarketPhase.AFTER_HOURS;
        status = new Status(feed,day,idle ? Phase.IDLE : Phase.STREAMING,heartbeat,lastTrade,lastBook);
        if (real() && controls != null) {
            if (phase == MarketPhase.REGULAR) {
                var prints = commit.added().stream().filter(row -> row.trade()!=null)
                        .map(row -> new MarketAlertEngine.Print(row.trade(),row.received())).toList();
                watches.accept(new MarketAlertEngine.Frame(feed,controls.pulse(),prints));
            } else watches.accept(MarketAlertEngine.Frame.offline());
        }
        return commit.ack();
    }

    private MarketEvent.Trade latestTrade(String symbol) {
        var print = trades.get(symbol);
        return print == null ? null : print.event();
    }

    private boolean recent(Instant at, Instant now) {
        return !at.isAfter(now) && at.isAfter(now.minusMillis(ttl));
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
    }

    private boolean current(long feed) {
        var s=status;
        return s.feedId()==feed && (s.phase()==Phase.IDLE || s.phase()==Phase.STREAMING)
                && recent(s.heartbeatAt(),clock.instant());
    }

    History history(String symbol, Period period, Basis basis,
                    LocalDate from, LocalDate to, Clock requestClock) {
        return store.history.read(symbol,period,basis,from,to,requestClock);
    }

    @Override public QuoteClientProvider.Client krx(long feed,String symbol,Clock requestClock) {
        return new QuoteClientProvider.Client() {
            @Override public Price price() {
                var e = latestTrade(symbol);
                if (!current(feed) || e==null || e.generation()!=feed
                        || !recent(LatestTickSource.exchangeTime(e),clock.instant())) throw unavailable();
                return Price.fromTick(e.tick(),Venue.KRX,e.receivedAt().atZone(KST).toOffsetDateTime());
            }
            @Override public QuoteClientProvider.ScreeningQuote screeningQuote() {
                if (!current(feed)) throw unavailable();
                var print = trades.get(symbol);
                if (print == null || print.event().generation() != feed) return null;
                var event = print.event();
                var at = LatestTickSource.exchangeTime(event);
                if (!recent(at,clock.instant())) return null;
                var cap = shares.marketCap(event.tick());
                if (!current(feed)) throw unavailable();
                if (!recent(at,clock.instant())) return null;
                var price = Price.fromTick(event.tick(),Venue.KRX,event.receivedAt().atZone(KST).toOffsetDateTime(),cap);
                return new QuoteClientProvider.ScreeningQuote(price,print.tradingValueKrw(),at);
            }
            @Override public History history(Period period,
                                             Basis basis, LocalDate from, LocalDate to) {
                return KiwoomBridge.this.history(symbol,period,basis,from,to,requestClock);
            }
            @Override public ViStatus viStatus() {
                long version = revision;
                var state = checks;
                var op = operation;
                var now = clock.instant();
                if (!real() || (version & 1)!=0 || state==null || op==null || !current(feed)) throw unavailable();
                var reason = state.reason(symbol,now,Duration.ofMillis(ttl),
                        KiwoomRow.instant(op.receivedUs()));
                var risk = state.instruments().get(symbol);
                boolean known = risk!=null && reason!=OrderBlock.Reason.RISK_STALE;
                var snapshot = new RiskSnapshot(risk==null ? null : risk.observed().atZone(KST).toOffsetDateTime(),
                        known ? risk.halted() : null,reason==null ? null : reason.name());
                if (version!=revision || !current(feed)) throw unavailable();
                var at = now.atZone(KST).toOffsetDateTime();
                return new ViStatus(symbol,Venue.KRX,at.toLocalDate(),at,known ? risk.viActive() : null,
                        null,null,snapshot);
            }
            @Override public Session session() {
                var op = operation;
                if (op==null || !current(feed)) throw unavailable();
                var at = KiwoomRow.instant(op.receivedUs()).atZone(KST).toOffsetDateTime();
                return new Session(symbol,Venue.KRX,at.toLocalDate(),op.phase(),op.code(),at.toOffsetTime(),at);
            }
        };
    }

    @Override public MarketCalendar calendar(long feed,Clock requestClock) {
        if (!current(feed)) throw unavailable();
        return confirmedDay(requestClock);
    }

    MarketCalendar confirmedDay(Clock requestClock) {
        if (!real()) throw unavailable();
        return days.calendar(requestClock);
    }

    private KiwoomLiveChecks regular(long feed, MarketKey key, Instant now) {
        var state = checks;
        var op = operation;
        if (!real() || key.venue()!=Venue.KRX || !days.regularHours(key.tradingDay(),now)
                || !current(feed) || state==null || op==null || op.phase()!=MarketPhase.REGULAR
                || !days.regularHours(key.tradingDay(),KiwoomRow.instant(op.receivedUs()))
                || !recent(state.pulse(),now))
            throw new OrderBlock(OrderBlock.Reason.MARKET_UNAVAILABLE);
        return state;
    }

    Instant cancelAt(long feed, MarketKey key) {
        long version = revision;
        var state = regular(feed,key,clock.instant());
        if ((version & 1)!=0 || version!=revision || !current(feed)) throw new OrderBlock(OrderBlock.Reason.MARKET_UNAVAILABLE);
        return state.pulse();
    }

    StreamingOrderSource.Quote checked(long feed, MarketKey key, Duration maxAge) {
        long version = revision;
        var now = clock.instant();
        var state = regular(feed,key,now);
        var op = operation;
        var trade = latestTrade(key.symbol());
        var book = books.get(key.symbol());
        if (op==null || trade==null || book==null || trade.generation()!=feed || book.generation()!=feed)
            throw new OrderBlock(OrderBlock.Reason.MARKET_UNAVAILABLE);
        var age = maxAge.compareTo(Duration.ofMillis(ttl)) < 0 ? maxAge : Duration.ofMillis(ttl);
        var quote = state.quote(key,now,age,KiwoomRow.instant(op.receivedUs()),trade,book);
        if ((version & 1)!=0 || version!=revision || !current(feed)) throw new OrderBlock(OrderBlock.Reason.MARKET_UNAVAILABLE);
        return quote;
    }

    @Override public CandleHistory minutes(long feed) {
        return (market,before,limit) -> {
            if (!current(feed) || !status.tradingDay().equals(market.tradingDay())) throw unavailable();
            return store.before(market,before,limit);
        };
    }

    @Override public ChartSubscription openChart(long feed,MarketKey key) {
        if (!current(feed) || key.venue()!=Venue.KRX || !key.tradingDay().equals(status.tradingDay()))
            throw unavailable();
        return new ChartSubscription() {
            private volatile boolean closed;
            @Override public View select(Venue venue) {
                if (venue!=Venue.KRX) throw unavailable();
                return view();
            }
            @Override public View view() {
                var e = books.get(key.symbol());
                if (closed || !current(feed) || e==null || e.generation()!=feed)
                    return new View(Venue.KRX,BookState.WAITING,Optional.empty());
                if (!recent(key.tradingDay().atTime(e.book().time()).atZone(KST).toInstant(),clock.instant()))
                    return new View(Venue.KRX,BookState.STALE,Optional.empty());
                return new View(Venue.KRX,BookState.READY,Optional.of(e));
            }
            @Override public boolean accepts(SubscriptionKey subscription,long generation) {
                return !closed && generation==feed && current(feed) && subscription.accountId()==feed
                        && subscription.source()==MarketDataProvider.Source.LIVE && key.equals(subscription.market());
            }
            @Override public Optional<MarketEvent.Trade> latestTick(MarketKey market) {
                return Optional.ofNullable(latestTrade(key.symbol()))
                        .filter(e -> key.equals(market) && accepts(e.key(),e.generation())
                                && recent(LatestTickSource.exchangeTime(e),clock.instant()));
            }
            @Override public void close() { closed=true; }
        };
    }
}
