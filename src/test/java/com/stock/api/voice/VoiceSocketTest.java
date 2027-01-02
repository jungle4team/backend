package com.stock.api.voice;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.stock.api.auth.AccountMarketHandshake.Member;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;

class VoiceSocketTest {
    /** Keeps talking and answers the close frame, but leaves TCP open until the relay lets go. */
    private static boolean relayReleases(ServerSocket server) throws Exception {
        try (var peer = server.accept()) {
            peer.setSoTimeout(8000);
            var in = peer.getInputStream();
            var head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) head.append((char) in.read());
            String key = head.toString().lines().filter(l -> l.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:"))
                    .findFirst().orElseThrow().split(":",2)[1].trim();
            var accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
            var out = peer.getOutputStream();
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            // Two text frames: the first stops the link inside onText, the second stays unread.
            out.write(new byte[]{(byte) 0x81,2,'{','}',(byte) 0x81,2,'{','}'});
            out.write(new byte[]{(byte) 0x88,2,3,(byte) 0xe8});
            out.flush();
            try { while (in.read() >= 0) { /* drain the relay's close frame */ } }
            catch (SocketTimeoutException kept) { return false; }
            catch (SocketException reset) { return true; }
            return true;
        }
    }

    @Test void releasesTheAiSocketWhenTheBrowserLeavesMidReply() throws Exception {
        var member = mock(Member.class);
        when(member.valid()).thenReturn(true);
        var browser = mock(WebSocketSession.class);
        when(browser.getId()).thenReturn("tab");
        when(browser.getPrincipal()).thenReturn(member);
        when(browser.isOpen()).thenReturn(true);
        doThrow(new IllegalStateException("closed")).when(browser).sendMessage(any());
        try (var server = new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));
             var worker = Executors.newSingleThreadExecutor();
             var target = new VoiceTarget(false,"http://127.0.0.1:"+server.getLocalPort(),
                     "http://localhost:5173",UUID.randomUUID().toString());
             var relay = new VoiceSocket(target,new VoiceLimits())) {
            var released = worker.submit(() -> relayReleases(server));
            relay.afterConnectionEstablished(browser);
            assertTrue(released.get(12,TimeUnit.SECONDS));
            verify(browser).close(CloseStatus.SERVER_ERROR);
        }
    }
}
