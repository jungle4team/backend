package com.stock.api.kis;

import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import java.net.http.WebSocket;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.mockito.Mockito.*;

/** Live provider and identical verdicts against an in-memory peer. No HTTP or user credentials. */
public final class DirectSelfTest {
    final Clock clock;
    final DirectFeed trial;
    final AtomicLong volume = new AtomicLong(100);
    final boolean omitBook;
    final KisMarketClient client = mock(KisMarketClient.class);
    final Set<String> channels = new TreeSet<>();
    volatile WebSocket.Listener peer;
    volatile WebSocket socket;

    DirectSelfTest(Venue venue, boolean omitBook) {
        this.omitBook = omitBook;
        clock = Clock.fixed(Instant.parse(venue==Venue.KRX ? "2026-12-29T00:05:03Z":"2026-12-28T07:00:03Z"),
                DirectFeed.KST);
        trial = new DirectFeed(new MarketKey("005930",venue,LocalDate.now(clock)));
        when(client.approval(any(),any())).thenReturn(CompletableFuture.completedFuture("test"));
        when(client.snapshot(any(),any(),any(),any())).thenAnswer(i -> {
            trial.snapshots.incrementAndGet();
            return CompletableFuture.completedFuture(volume.get());
        });
        when(client.connect(any())).thenAnswer(i -> {
            peer = i.getArgument(0,WebSocket.Listener.class);
            channels.clear();
            socket = mock(WebSocket.class);
            trial.socket = socket;
            trial.connections.incrementAndGet();
            when(socket.sendText(anyString(),eq(true))).thenAnswer(call -> {
                String tr = DirectFeed.JSON.readTree(call.getArgument(0,String.class)).at("/body/input/tr_id").asString();
                channels.add(tr);
                peer.onText(socket,"{\"header\":{\"tr_id\":\""+tr+"\",\"tr_key\":\"005930\"},"
                    +"\"body\":{\"rt_cd\":\"0\",\"msg_cd\":\"OPSP0000\"}}",true);
                return CompletableFuture.completedFuture(socket);
            });
            when(socket.sendClose(anyInt(),anyString())).thenAnswer(call -> {
                channels.clear();
                peer.onClose(socket,1000,"closed");
                return CompletableFuture.completedFuture(socket);
            });
            peer.onOpen(socket);
            return CompletableFuture.completedFuture(socket);
        });
    }

    void frame(String tr) {
        boolean trade = tr.endsWith("CNT0");
        if (!trade && trial.connections.get()>1 && omitBook) return;
        String[] fields = new String[trade ? 47 : trial.regular ? 63 : 65];
        Arrays.fill(fields,"0");
        fields[0]="005930"; fields[1]=trial.regular?"090502":"160002";
        if (trade) {
            fields[2]="100"; fields[12]="1"; fields[13]=Long.toString(volume.incrementAndGet());
            fields[33]=trial.regular?"20261229":"20261228"; fields[34]=trial.regular?"20":"30"; fields[35]="N";
            fields[46]=trial.regular?"2":"3";
        } else {
            fields[3]="101"; fields[13]="99"; fields[23]="5"; fields[33]="6";
            if (trial.regular) fields[62]="2";
        }
        peer.onText(socket,"0|"+tr+"|001|"+String.join("^",fields),true);
    }

    void run() throws Exception {
        trial.attach(client,"test","test","test",clock);
        try (var executor=Executors.newSingleThreadScheduledExecutor()) {
            var pump = executor.scheduleWithFixedDelay(() -> {
                synchronized (trial.feed) { for (String tr : List.copyOf(channels)) frame(tr); }
            },10,45,TimeUnit.MILLISECONDS);
            try {
                boolean passed = trial.verify(Duration.ofSeconds(5));
                if (passed == omitBook || !trial.blocked || trial.connections.get()!=2 || trial.invalid)
                    throw new AssertionError("Wrong verdict "+trial.market+" "+trial.current.summary());
            } finally {
                pump.cancel(false);
                trial.feed.close();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        for (var venue : List.of(Venue.KRX,Venue.NXT)) new DirectSelfTest(venue,false).run();
        new DirectSelfTest(Venue.KRX,true).run();
        // Also exercise direct-client spy setup without ever giving it a subscription.
        try (var c = spy(new KisMarketClient())) {
            var trial = new DirectFeed(new MarketKey("005930",Venue.KRX,LocalDate.of(2026,12,29)));
            trial.observeClient(c);
        }
        System.out.println("OK KRX, NXT, missing post-reconnect book, direct observer setup");
    }
}
