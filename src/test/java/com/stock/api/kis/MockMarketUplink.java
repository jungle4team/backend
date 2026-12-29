package com.stock.api.kis;

import java.net.http.WebSocket;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.market.stream.MarketDataProvider.KST;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Replace only the broker network. Exercise the real provider's registration queue and feed parser. */
public final class MockMarketUplink {
    private final KisMarketClient client;
    private final BlockingQueue<String> requests = new LinkedBlockingQueue<>();
    private final WebSocket socket = mock(WebSocket.class);
    private volatile WebSocket.Listener listener;
    private final ObjectMapper json = new ObjectMapper();

    public MockMarketUplink(KisMarketClient client) {
        this.client = client;
        when(client.approval("server", "secret")).thenReturn(CompletableFuture.completedFuture("approval"));
        when(client.minuteRepair(any(), eq("server"), eq("secret"), any(), any()))
                .thenReturn((key, from, through) -> Optional.empty());
        when(client.snapshot(any(), eq("server"), eq("secret"), any()))
                .thenAnswer(call -> CompletableFuture.completedFuture(100L));
        when(client.bookSnapshot(any(), eq("server"), eq("secret"), any()))
                .thenAnswer(call -> CompletableFuture.completedFuture(null));
        when(socket.sendText(anyString(), eq(true))).thenAnswer(call -> {
            requests.add(call.getArgument(0, String.class));
            return CompletableFuture.completedFuture(socket);
        });
        when(client.connect(any())).thenAnswer(call -> {
            listener = call.getArgument(0, WebSocket.Listener.class);
            listener.onOpen(socket);
            return CompletableFuture.completedFuture(socket);
        });
    }

    public void acknowledgeHynix() throws InterruptedException {
        acknowledgeHynix(false);
    }

    void acknowledgeHynix(boolean rejectBook) throws InterruptedException {
        var registrations = new HashSet<String>();
        for (int i = 0; i < 4; i++) {
            var tr = acknowledgeRegistration(rejectBook);
            assertTrue(registrations.add(tr), "Duplicate " + tr);
        }
        assertEquals(Set.of("H0STCNT0", "H0NXCNT0", "H0UNCNT0", "H0STASP0"), registrations);
        verify(client, timeout(5000).times(3)).snapshot(any(), eq("server"), eq("secret"), any());
        if (!rejectBook) verify(client, timeout(5000)).bookSnapshot(any(), eq("server"), eq("secret"), any());
    }

    void acknowledgeHynixBook() throws InterruptedException {
        assertEquals("H0STASP0", acknowledgeRegistration(false));
        verify(client, timeout(5000)).bookSnapshot(any(), eq("server"), eq("secret"), any());
    }

    private String acknowledgeRegistration(boolean rejectBook) throws InterruptedException {
        var payload = requests.poll(8, TimeUnit.SECONDS);
        assertNotNull(payload, "Missing subscription");
        var request = json.readTree(payload);
        assertEquals("1", request.at("/header/tr_type").asString());
        assertEquals("000660", request.at("/body/input/tr_key").asString());
        var tr = request.at("/body/input/tr_id").asString();
        boolean deny = rejectBook && tr.equals("H0STASP0");
        listener.onText(socket, """
                {"header":{"tr_id":"%s","tr_key":"000660"},"body":{"rt_cd":"%s","msg_cd":"%s"}}
                """.formatted(tr, deny ? "1" : "0", deny ? "DENIED" : "OPSP0000"), true);
        return tr;
    }

    public void trade(long cumulative) {
        var at = ZonedDateTime.now(KST);
        var row = new String[47];
        Arrays.fill(row, "0");
        row[0] = "000660";
        row[1] = at.format(DateTimeFormatter.ofPattern("HHmmss"));
        row[2] = "100";
        row[12] = "1";
        row[13] = Long.toString(cumulative);
        row[33] = at.format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        row[34] = "20";
        row[35] = "N";
        row[46] = "2";
        listener.onText(socket, "0|H0STCNT0|001|" + String.join("^", row), true);
    }

    public void book() { book(101); }

    void book(long ask) {
        var row = new String[63];
        Arrays.fill(row, "0");
        row[0] = "000660";
        row[1] = ZonedDateTime.now(KST).format(DateTimeFormatter.ofPattern("HHmmss"));
        row[3] = Long.toString(ask); row[13] = "99"; row[23] = "10"; row[33] = "10";
        row[62] = "2";
        listener.onText(socket, "0|H0STASP0|001|" + String.join("^", row), true);
    }

    public void verifyShared() {
        verify(client).track(any());
        verify(client).approval("server", "secret");
        verify(client).connect(any());
        verify(client).minuteRepair(any(), eq("server"), eq("secret"), any(), any());
        verify(socket, times(4)).sendText(anyString(), eq(true));
        assertTrue(requests.isEmpty());
    }

    public void verifyClosed() { verify(socket, timeout(5000)).abort(); }
}
