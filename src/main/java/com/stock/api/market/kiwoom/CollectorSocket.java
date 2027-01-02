package com.stock.api.market.kiwoom;

import java.io.IOException;
import java.util.*;
import org.springframework.http.server.*;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Machine-only WSS endpoint. Browser login, cookies, query credentials and forwarded identity are not accepted. */
final class CollectorSocket extends TextWebSocketHandler implements HandshakeInterceptor {
    static final String PATH = "/internal/kiwoom/v1";
    private static final String FEED = CollectorSocket.class.getName();
    private static final int MAX = 512 * 1024;
    private final CollectorHandshake handshake;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final KiwoomBridge bridge;

    CollectorSocket(String id,String token,KiwoomBridge bridge,String live) {
        handshake = new CollectorHandshake(PATH, id, token, bridge.real(), live);
        this.bridge=bridge;
    }

    @Override public boolean beforeHandshake(ServerHttpRequest req,ServerHttpResponse res,
                                             WebSocketHandler handler,Map<String,Object> attributes) {
        return handshake.beforeHandshake(req, res, handler, attributes);
    }

    @Override public void afterHandshake(ServerHttpRequest req,ServerHttpResponse res,
                                         WebSocketHandler handler,Exception exception) {}

    @Override public void afterConnectionEstablished(WebSocketSession socket) {
        socket.setTextMessageSizeLimit(MAX);
    }

    private static long number(JsonNode field) {
        if (!field.isIntegralNumber() || !field.canConvertToLong()) throw new IllegalArgumentException();
        return field.asLong();
    }

    @Override protected void handleTextMessage(WebSocketSession socket,TextMessage message) throws IOException {
        try {
            if (message.getPayloadLength()>MAX) throw new IllegalArgumentException();
            var body=JSON.readTree(message.getPayload());
            if (number(body.path("v"))!=1) throw new IllegalArgumentException();
            String type=body.path("type").asString("");
            var feed=(Long)socket.getAttributes().get(FEED);
            long ack;
            if (feed==null) {
                if (!type.equals("HELLO") || !(bridge.real() ? "KIWOOM_LIVE_KRX" : "KIWOOM_MOCK_KRX").equals(body.path("source").asString("")))
                    throw new IllegalArgumentException();
                var cursor=bridge.connect(number(body.path("sessionUs")));
                socket.getAttributes().put(FEED,cursor.feed());
                ack=cursor.ack();
            } else {
                if (!type.equals("TAIL") && !type.equals("BACKFILL")) throw new IllegalArgumentException();
                var rows=body.path("rows");
                if (!rows.isArray() || rows.size()>512) throw new IllegalArgumentException();
                var values=new ArrayList<List<String>>();
                for (var row:rows) {
                    if (!row.isArray() || row.size()>70) throw new IllegalArgumentException();
                    var fields=new ArrayList<String>(row.size());
                    for (var value:row) {
                        if (!value.isString() || value.asString().length()>24) throw new IllegalArgumentException();
                        fields.add(value.asString());
                    }
                    values.add(fields);
                }
                var op=body.path("operation");
                var observation=op.isMissingNode() ? null : new KiwoomBridge.Operation(
                        op.path("code").asString(""),number(op.path("receivedUs")));
                var live = type.equals("TAIL") && bridge.real();
                if (!live && (body.has("pulseUs") || body.has("instruments"))) throw new IllegalArgumentException();
                ack=bridge.accept(feed,type.equals("TAIL"),values,observation,live ? checks(body) : null);
            }
            reply(socket,"ACK",ack);
        } catch (KiwoomStore.Gap missing) {
            retire(socket);
            reply(socket,"GAP",missing.ack);
            socket.close(CloseStatus.POLICY_VIOLATION);
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException invalid) {
            retire(socket);
            socket.close(CloseStatus.BAD_DATA);
        } catch (RuntimeException failure) {
            // Never log the frame, headers or driver exception (may include input data).
            retire(socket);
            socket.close(CloseStatus.SERVER_ERROR);
        }
    }

    private static boolean flag(JsonNode field) {
        if (!field.isBoolean()) throw new IllegalArgumentException();
        return field.asBoolean();
    }

    private static KiwoomLiveChecks checks(JsonNode body) {
        var instruments=body.path("instruments");
        if (!instruments.isArray() || instruments.size()>512) throw new IllegalArgumentException();
        var states=new HashMap<String,KiwoomLiveChecks.Instrument>();
        for (var row : instruments) {
            if (!row.path("symbol").isString()) throw new IllegalArgumentException();
            var state=new KiwoomLiveChecks.Instrument(KiwoomRow.instant(number(row.path("observedUs"))),
                    number(row.path("lower")),number(row.path("upper")),
                    flag(row.path("halted")),flag(row.path("viActive")));
            if (states.putIfAbsent(row.path("symbol").asString(),state)!=null)
                throw new IllegalArgumentException();
        }
        return new KiwoomLiveChecks(KiwoomRow.instant(number(body.path("pulseUs"))),states);
    }

    private void reply(WebSocketSession socket,String type,long ack) throws IOException {
        socket.sendMessage(new TextMessage(JSON.writeValueAsString(Map.of("v",1,"type",type,"ack",ack))));
    }

    @Override public void afterConnectionClosed(WebSocketSession socket, CloseStatus reason) {
        retire(socket);
    }

    private void retire(WebSocketSession socket) {
        if (socket.getAttributes().remove(FEED) instanceof Long feed) bridge.disconnect(feed);
    }
}
