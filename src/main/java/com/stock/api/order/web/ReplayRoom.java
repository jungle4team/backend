package com.stock.api.order.web;

import com.stock.api.alert.AlertRoom;
import com.stock.api.alert.AlertRooms;
import com.stock.api.kis.ReplayMarketProvider;
import com.stock.api.market.candle.*;
import com.stock.api.market.model.*;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.stream.*;
import com.stock.api.market.stream.MarketSubscriptions.Lease;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.application.VirtualOrderService.Owner;
import com.stock.api.order.mock.MockOrderClient;
import com.stock.api.order.mock.MockOrderServer;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.io.IOException;
import javax.sql.DataSource;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;

import static com.stock.api.market.stream.MarketDataProvider.KST;
import static com.stock.api.market.stream.MarketDataProvider.Source.REPLAY;
import static com.stock.api.market.recovery.MarketRecovery.Channel.*;

/** One explicitly local rehearsal. No account lookup, live network or fallback gateway. */
final class ReplayRoom implements VirtualOrderService.Access, AutoCloseable {
    static final String SYMBOL = "005930";
    private static final long SCOPE = 1;
    private final Owner owner = new Owner(SCOPE, new VirtualAccount(UUID.randomUUID()));
    private final ReplayCandles history = new ReplayCandles();
    private final CandleTimeline timeline;
    private final MarketKey key;
    private final Lease trades;
    private final MockOrderServer server;
    final MockOrderClient client;
    final ReplayMarketProvider feed;
    private final AlertRooms alerts;
    final UUID sessionId = UUID.randomUUID();
    private MarketEvent.Trade trade;
    private MarketEvent.Book depth;

    ReplayRoom(Path tape, Duration warmup, AlertRooms alerts, DataSource database) throws IOException {
        UUID roomId = recordingId(tape);
        this.alerts = alerts;
        feed = new ReplayMarketProvider(tape, SCOPE, new MarketRecovery.Policy(5000, 10000, 90000, 12000),
                event -> accept((MarketEvent) event));
        key = new MarketKey(SYMBOL, MarketKey.Venue.KRX, LocalDate.ofInstant(feed.clock().instant(), KST));
        timeline = new CandleTimeline(key, REPLAY, feed.clock(), Duration.ZERO,
                (market, from, to) -> Optional.empty(), history);
        trades = feed.acquire(new SubscriptionKey(SCOPE, key, TRADE, REPLAY));
        feed.acquire(new SubscriptionKey(SCOPE, key, BOOK, REPLAY));
        String token = UUID.randomUUID().toString();
        server = new MockOrderServer(0, token, feed, SCOPE, new Balance(owner.account(), 10_000_000, 0, Map.of()));
        client = new MockOrderClient(server.port(), token);
        try {
            feed.advance(warmup);
            if (feed.finished() || trade == null || depth == null)
                throw new IllegalStateException("Expected a Samsung KRX recording with trades and books");
            alerts.bind(SCOPE, AlertRoom.observe(SCOPE, feed, owner.account(), Duration.ofSeconds(5), key, server::confirms),
                    database, roomId);
        } catch (RuntimeException ex) {
            close();
            throw ex;
        }
    }

    // Restarting the same recording keeps its inbox. Replacing the file starts a new room.
    private static UUID recordingId(Path tape) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var stream = new DigestInputStream(Files.newInputStream(tape), digest)) {
                stream.transferTo(OutputStream.nullOutputStream());
            }
            var id = ByteBuffer.wrap(digest.digest());
            return new UUID(id.getLong(), id.getLong());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    // Provider serializes playback, state reads and eligibility under its monitor.
    private void accept(MarketEvent event) {
        if (event.source() != REPLAY || !event.key().market().equals(key)) return;
        if (event instanceof MarketEvent.Trade t) {
            timeline.accept(t);
            if (trade == null || t.generation() != trade.generation()
                    || t.tick().cumulativeVolume() > trade.tick().cumulativeVolume()) trade = t;
        } else if (event instanceof MarketEvent.Book b) {
            depth = b;
            server.onBook(b).forEach(alerts::order);
        }
        alerts.market(event);
    }

    void notifyOrder(Receipt receipt) {
        if (receipt != null) alerts.order(receipt);
    }

    private boolean ready() {
        return feed.failure() == null && trade != null && depth != null
                && trade.generation() == depth.generation() && trades.canEvaluate(trade.generation())
                && depth.book().phase() == MarketPhase.REGULAR && trade.tick().phase() == MarketPhase.REGULAR;
    }

    @Override public Owner requireOwner() { return owner; }

    @Override public void requireTradable(Owner requester, LimitOrder order) {
        synchronized (feed) {
            if (!owner.equals(requester) || !order.key().account().equals(owner.account()))
                throw new SecurityException("Unknown replay account");
            if (!ready() || !feed.playing() || !order.tradingDay().equals(key.tradingDay()))
                throw new IllegalStateException("Replay not ready");
            // Restrict this recording to its known instrument and price band.
            if (!SYMBOL.equals(order.symbol()) || order.limitPrice() < 100_000 || order.limitPrice() >= 200_000
                    || order.limitPrice() % 100 != 0)
                throw new IllegalArgumentException("Invalid rehearsal order");
        }
    }

    record Snapshot(LocalDate tradingDay, LocalTime time, boolean ready, boolean finished,
                    TradeTick tick, OrderBook book, List<MinuteCandle> candles) {}

    Snapshot snapshot() {
        synchronized (feed) {
            if (feed.failure() != null) throw new IllegalStateException("Playback failed");
            if (!feed.playing() && !feed.finished()) feed.play(1);
            timeline.advance();
            var time = feed.clock().instant().atZone(KST).toLocalTime().withNano(0);
            var bars = new ArrayList<>(history.before(key, Optional.empty(), 59));
            timeline.preview(time).ifPresent(bars::add);
            boolean valid = ready();
            return new Snapshot(key.tradingDay(), time, valid, feed.finished(),
                    valid ? trade.tick() : null, valid ? depth.book() : null, List.copyOf(bars));
        }
    }

    @Override public void close() {
        feed.pause();
        alerts.unbind(SCOPE);
        client.close();
        server.close();
        feed.close();
    }
}
