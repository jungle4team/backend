package com.stock.api.voice;

import com.stock.api.auth.AccountMarketHandshake.Member;
import java.io.IOException;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/** Each browser socket owns one independent AI event connection. Audio stays on WebRTC. */
final class VoiceSocket extends TextWebSocketHandler implements HandshakeInterceptor, AutoCloseable {
    private static final int MAX_EVENT = 16384;
    private static final long DEADLINE = Duration.ofSeconds(180).toNanos();
    private final VoiceTarget target;
    private final VoiceLimits limits;
    private final Map<String, Link> links = new ConcurrentHashMap<>();
    private final ScheduledExecutorService expiry = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("voice-session-expiry").factory());

    VoiceSocket(VoiceTarget target, VoiceLimits limits) {
        this.target = target;
        this.limits = limits;
        expiry.scheduleWithFixedDelay(() -> links.values().forEach(Link::check), 1, 1, TimeUnit.SECONDS);
    }

    @Override public boolean beforeHandshake(ServerHttpRequest req, ServerHttpResponse res,
                                            WebSocketHandler handler, Map<String,Object> attrs) {
        if (!List.of(target.origin).equals(req.getHeaders().get("Origin"))) {
            res.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }
        return true;
    }

    @Override public void afterHandshake(ServerHttpRequest req, ServerHttpResponse res,
                                         WebSocketHandler handler, Exception error) {}

    @Override public void afterConnectionEstablished(WebSocketSession browser) throws IOException {
        if (!(browser.getPrincipal() instanceof Member member) || !member.valid() || expiry.isShutdown()) {
            browser.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        browser.setTextMessageSizeLimit(MAX_EVENT * 4);
        var link = new Link(browser, member);
        links.put(browser.getId(), link);
        long open = links.values().stream().filter(l -> l.member.userId() == member.userId()).count();
        if (open > VoiceLimits.SOCKETS || !limits.enter()) {
            link.stop(new CloseStatus(1013));
            return;
        }
        try { link.connect(); }
        finally { limits.leave(); }
    }

    @Override protected void handleTextMessage(WebSocketSession browser, TextMessage message) {
        var link = links.get(browser.getId());
        if (link != null) link.forward(message.getPayload());
    }

    @Override public void afterConnectionClosed(WebSocketSession browser, CloseStatus status) {
        var link = links.get(browser.getId());
        if (link != null) link.stop(CloseStatus.NORMAL);
    }

    @Override public void handleTransportError(WebSocketSession browser, Throwable error) {
        var link = links.get(browser.getId());
        if (link != null) link.stop(CloseStatus.SERVER_ERROR);
    }

    @Override public void close() {
        expiry.shutdownNow();
        links.values().forEach(link -> link.stop(CloseStatus.GOING_AWAY));
    }

    private final class Link implements WebSocket.Listener {
        private final WebSocketSession browser;
        private final Member member;
        private final long started = System.nanoTime();
        private final AtomicBoolean stopped = new AtomicBoolean();
        private final StringBuilder fragments = new StringBuilder();
        private volatile WebSocket ai;

        Link(WebSocketSession browser, Member member) {
            this.browser = browser;
            this.member = member;
        }

        void connect() {
            CompletableFuture<WebSocket> pending = null;
            try {
                pending = target.client.newWebSocketBuilder().connectTimeout(VoiceTarget.CONNECT)
                        .header("Authorization", target.authorization()).header("Origin", target.origin)
                        .buildAsync(target.events, this);
                // The servlet dispatches the first browser message after this callback returns.
                ai = pending.get(6, TimeUnit.SECONDS);
                if (check()) ai.request(1);
                else ai.abort();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stop(CloseStatus.GOING_AWAY);
            } catch (ExecutionException | TimeoutException | RuntimeException e) {
                stop(CloseStatus.SERVER_ERROR);
            } finally {
                if (pending != null && !pending.isDone()) pending.cancel(true);
            }
        }

        @Override public void onOpen(WebSocket ws) {
            // Do not request messages until connect() owns the socket.
            if (stopped.get()) ws.abort();
        }

        boolean check() {
            if (stopped.get()) return false;
            if (!member.valid()) stop(CloseStatus.POLICY_VIOLATION);
            else if (!browser.isOpen() || System.nanoTime()-started >= DEADLINE) stop(CloseStatus.NORMAL);
            return !stopped.get();
        }

        void forward(String text) {
            if (!check()) return;
            if (text.codePointCount(0,text.length()) > MAX_EVENT) {
                stop(CloseStatus.TOO_BIG_TO_PROCESS);
                return;
            }
            try {
                // Bound backpressure and preserve the order of deltas and cancel messages.
                ai.sendText(text,true).get(5,TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stop(CloseStatus.GOING_AWAY);
            } catch (ExecutionException | TimeoutException | RuntimeException e) {
                stop(CloseStatus.SERVER_ERROR);
            }
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence text, boolean last) {
            if (!check()) return null;
            if (fragments.length()+text.length()>262144) {
                stop(CloseStatus.TOO_BIG_TO_PROCESS);
                return null;
            }
            fragments.append(text);
            try {
                if (last) {
                    browser.sendMessage(new TextMessage(fragments.toString()));
                    fragments.setLength(0);
                }
                ws.request(1);
            } catch (IOException | RuntimeException e) {
                stop(CloseStatus.SERVER_ERROR);
            }
            return null;
        }

        @Override public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer bytes, boolean last) {
            stop(CloseStatus.NOT_ACCEPTABLE);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            stop(switch (code) {
                case 1000 -> CloseStatus.NORMAL;
                case 1001 -> CloseStatus.GOING_AWAY;
                case 1008 -> CloseStatus.POLICY_VIOLATION;
                case 1009 -> CloseStatus.TOO_BIG_TO_PROCESS;
                case 1013 -> new CloseStatus(1013);
                default -> CloseStatus.SERVER_ERROR;
            });
            return null;
        }

        @Override public void onError(WebSocket ws, Throwable error) { stop(CloseStatus.SERVER_ERROR); }

        void stop(CloseStatus status) {
            if (!stopped.compareAndSet(false,true)) return;
            links.remove(browser.getId(),this);
            var upstream = ai;
            if (upstream!=null) {
                try {
                    upstream.sendClose(WebSocket.NORMAL_CLOSURE,"").orTimeout(2,TimeUnit.SECONDS)
                            .exceptionally(e -> { upstream.abort(); return null; });
                } catch (RuntimeException closed) { upstream.abort(); }
                // A link stopped inside onText has no outstanding request, so the JDK never reads the
                // peer's close frame and would keep the socket. Abort is harmless after a clean close.
                CompletableFuture.delayedExecutor(2,TimeUnit.SECONDS).execute(upstream::abort);
            }
            try {
                if (browser.isOpen()) browser.close(status);
            } catch (IOException | RuntimeException alreadyClosed) { /* best effort */ }
        }
    }
}
