package com.stock.api.market.web;

import com.stock.api.market.stream.MarketCandle;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.subscription.MarketGap;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.springframework.context.event.EventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

final class MarketWebSocket extends TextWebSocketHandler implements AutoCloseable {
    private final MarketAccess access;
    private final long pingIntervalNanos;
    private boolean closed;
    private final MarketFanout fanout = new MarketFanout();

    private final ConcurrentHashMap<String, ChartTab> tabs = new ConcurrentHashMap<>();

    MarketWebSocket(MarketAccess access) { this(access, 30); }

    MarketWebSocket(MarketAccess access, int pingSeconds) {
        if (pingSeconds <= 0) throw new IllegalArgumentException("Invalid WebSocket ping interval");
        this.access = access;
        this.pingIntervalNanos = TimeUnit.SECONDS.toNanos(pingSeconds);
    }

    int activeRoutes() { return fanout.routes(); }

    @Override public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        var principal = session.getPrincipal();
        var uri = session.getUri();
        if (principal == null || uri == null || uri.getRawQuery() != null) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        var scope = access.authorize(principal).orElse(null);
        if (scope == null) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        boolean started = false;
        try {
            if (!scope.authorized().getAsBoolean()) {
                session.close(CloseStatus.POLICY_VIOLATION);
                return;
            }
            session.setTextMessageSizeLimit(1024);
            var id = session.getId();
            synchronized (this) {
                if (!closed && session.isOpen() && !tabs.containsKey(id)) {
                    var tab = new ChartTab(session, scope, fanout, pingIntervalNanos, owner -> {
                        tabs.remove(id, owner);
                        access.release(scope);
                    });
                    tabs.put(id, tab);
                    try {
                        tab.start();
                        started = true;
                    } finally {
                        if (!started) tabs.remove(id, tab);
                    }
                    return;
                }
            }
            if (session.isOpen()) session.close(CloseStatus.GOING_AWAY);
        } finally {
            if (!started) access.release(scope);
        }
    }

    @Override protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        var tab = tabs.get(session.getId());
        if (tab != null) tab.command(message.getPayload());
    }

    @Override protected void handlePongMessage(WebSocketSession session, PongMessage message) {
        var tab = tabs.get(session.getId());
        if (tab != null) tab.pong(message.getPayload());
    }

    // Publishers hold the provider lock. Never call into the chart or write to a socket here.
    @EventListener public void quote(MarketEvent event) {
        fanout.publish(event.key(), event);
    }

    @EventListener public void candle(MarketCandle event) {
        fanout.publish(event.key(), event);
    }

    @EventListener public void gap(MarketGap gap) {
        fanout.publish(gap.trades(), gap);
    }

    @Override public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        var tab = tabs.remove(session.getId());
        if (tab != null) tab.stop(status);
    }

    @Override public void handleTransportError(WebSocketSession session, Throwable error) {
        afterConnectionClosed(session, CloseStatus.SERVER_ERROR);
    }

    @Override public synchronized void close() {
        closed = true;
        tabs.values().forEach(tab -> tab.stop(CloseStatus.GOING_AWAY));
    }
}
