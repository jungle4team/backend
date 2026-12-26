package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.*;
import com.stock.api.market.stream.*;
import com.stock.api.market.subscription.MarketGap;
import java.io.*;
import java.net.http.WebSocket;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.databind.ObjectMapper;
import static org.mockito.Mockito.*;

/** Process-local transport adapter. Only the parent process talks to KIS. */
public final class JavaFeedTrial {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.system(MarketDataProvider.KST);
    private final MarketKey krx = new MarketKey("005930", Venue.KRX, LocalDate.now(CLOCK));
    private final Map<Integer, CompletableFuture<Long>> requests = new HashMap<>();
    private final Map<Venue, Long> counts = new EnumMap<>(Venue.class);
    private final Map<Venue, Long> generations = new EnumMap<>(Venue.class);
    private final WebSocket socket = mock(WebSocket.class);
    private WebSocket.Listener peer;
    private final KisMarketProvider feed;
    private final MarketSubscriptions.Lease trade;
    private KisChartSubscription chart;
    private long bookGen, books, gaps, blocked, faults, requestId;
    private boolean stopping;

    private static void emit(Object message) {
        System.out.println(JSON.writeValueAsString(message));
    }

    JavaFeedTrial(boolean limited) {
        // Nothing on this boundary can call a remote endpoint, even on a retry.
        var transport = mock(KisMarketClient.class);
        when(transport.approval(any(), any())).thenReturn(CompletableFuture.completedFuture("local"));
        when(transport.connect(any())).thenAnswer(i -> {
            if (peer != null) throw new IllegalStateException("Unexpected reconnect");
            peer = i.getArgument(0);
            peer.onOpen(socket);
            return CompletableFuture.completedFuture(socket);
        });
        when(socket.sendText(anyString(), eq(true))).thenAnswer(i -> {
            var msg = JSON.readTree(i.getArgument(0, String.class));
            var input = msg.at("/body/input");
            emit(Map.of("op","wire", "tr", input.path("tr_id").asString(),
                    "symbol", input.path("tr_key").asString(), "type", msg.at("/header/tr_type").asString()));
            return CompletableFuture.completedFuture(socket);
        });
        doAnswer(i -> { if (!stopping) emit(Map.of("op","aborted")); return null; }).when(socket).abort();
        when(transport.snapshot(any(), any(), any(), any())).thenAnswer(i -> {
            var market = i.getArgument(0, MarketKey.class);
            var future = new CompletableFuture<Long>();
            int id = Math.toIntExact(++requestId);
            requests.put(id, future);
            emit(Map.of("op","snapshot","id",id,"venue",market.venue().name()));
            return future;
        });
        feed = new KisMarketProvider(transport, 1, "local", "local",
                new Policy(5000, 10000, 90000, 12000), () -> CompletableFuture.failedFuture(new IllegalStateException()),
                this::event, limited ? 2 : 5, CLOCK, () -> System.nanoTime()/1_000_000, true);
        synchronized (feed) {
            trade = feed.acquire(new SubscriptionKey(1L, krx, Channel.TRADE));
            if (limited) feed.acquire(new SubscriptionKey(1L, krx, Channel.BOOK));
            else chart = feed.openChart(krx);
        }
    }

    private void event(Object event) {
        if (event instanceof MarketEvent.Trade t) {
            if (chart != null && !chart.accepts(t)) faults++;
            if (t.status().freshness() != Freshness.FRESH || t.status().phase() != com.stock.api.market.model.MarketPhase.REGULAR) return;
            Venue v = t.key().market().venue();
            Long previous = generations.put(v, t.generation());
            if (previous != null && previous != t.generation()) faults++;
            counts.merge(v, 1L, Long::sum);
        } else if (event instanceof MarketEvent.Book b && b.key().market().equals(krx)
                && b.status().freshness() == Freshness.FRESH) {
            bookGen = b.generation();
            books++;
        } else if (event instanceof MarketGap gap && gap.trades().market().equals(krx)) {
            gaps++;
            if (!trade.canEvaluate(gap.generation())) blocked++;
        }
    }

    private void status() {
        var view = chart == null ? null : chart.view();
        if (view != null && view.book().isPresent() &&
                (view.book().get().key().market().venue() != view.selected()
                    || view.state() != KisChartSubscription.BookState.READY)) faults++;
        var out = new LinkedHashMap<String,Object>();
        out.put("op","status");
        out.put("venue", view == null ? "KRX" : view.selected().name());
        out.put("state", view == null ? "PAIR" : view.state().name());
        out.put("trades", counts);
        out.put("books", books);
        out.put("bookGen", bookGen);
        out.put("tradeGen", generations.getOrDefault(Venue.KRX,0L));
        out.put("gaps", gaps);
        out.put("blocked", blocked);
        out.put("faults", faults);
        out.put("can", trade.canEvaluate(generations.getOrDefault(Venue.KRX,0L)));
        emit(out);
    }

    private void input(String line) {
        synchronized (feed) {
            if (line.equals("status")) status();
            else if (line.startsWith("select ")) {
                chart.select(Venue.valueOf(line.substring(7)));
                status();
            } else if (line.startsWith("rest ")) {
                var parts = line.split(" ");
                var request = requests.remove(Integer.valueOf(parts[1]));
                if (parts[2].equals("error")) request.completeExceptionally(new IOException());
                else request.complete(Long.parseLong(parts[2]));
            } else peer.onText(socket, line, true);
        }
    }

    public static void main(String[] args) throws IOException {
        var run = new JavaFeedTrial(args[0].equals("pair"));
        try (var in = new BufferedReader(new InputStreamReader(System.in))) {
            for (String line; (line = in.readLine()) != null;) run.input(line);
        } finally {
            synchronized (run.feed) {
                run.stopping = true;
                run.feed.close();
            }
        }
    }
}
