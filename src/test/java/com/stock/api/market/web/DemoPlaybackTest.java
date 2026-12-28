package com.stock.api.market.web;

import java.net.URI;
import java.net.http.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "market.websocket.enabled=true")
class DemoPlaybackTest {
    @LocalServerPort int port;
    @Autowired MarketAccess access;

    @Test void scheduledSimulationNeedsNoKeyAndRejectsClientSelectedIdentity() throws Exception {
        assertTrue(access.authorize(() -> "1").isEmpty());
        var endpoint = "ws://127.0.0.1:" + port + "/ws/market";
        var json = new ObjectMapper();
        try (var http = HttpClient.newHttpClient()) {
            var denied = new CompletableFuture<Integer>();
            http.newWebSocketBuilder().buildAsync(URI.create(endpoint + "?accountId=1"), new WebSocket.Listener() {
                @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                    denied.complete(code);
                    return null;
                }
            }).join();
            assertEquals(1008, denied.get(5, TimeUnit.SECONDS));
            var tick = new CompletableFuture<String>();
            var tab = http.newWebSocketBuilder().buildAsync(URI.create(endpoint), new WebSocket.Listener() {
                private final StringBuilder data = new StringBuilder();
                @Override public CompletionStage<?> onText(WebSocket ws, CharSequence payload, boolean last) {
                    data.append(payload);
                    if (last) {
                        var frame = json.readTree(data.toString());
                        if ("trade".equals(frame.path("type").asString())) tick.complete(data.toString());
                        data.setLength(0);
                    }
                    ws.request(1);
                    return null;
                }
            }).join();
            try {
                tab.sendText("""
                        {"type":"subscribe","symbol":"000660","venue":"INTEGRATED"}""", true).join();
                var event = json.readTree(tick.get(6, TimeUnit.SECONDS));
                assertEquals("REPLAY", event.path("source").asString());
                assertEquals("000660", event.at("/data/tick/symbol").asString());
                assertFalse(event.at("/data/status/canEvaluate").asBoolean());
            } finally {
                tab.abort();
            }
        }
    }
}
