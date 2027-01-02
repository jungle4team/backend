package com.stock.api.auth;

import jakarta.servlet.http.*;
import jakarta.websocket.*;
import jakarta.websocket.server.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.websocket.server.WsSci;

/** A separate loopback HTTP/WS listener. No credentials or application routes from the AI project. */
public final class VoiceMockAi implements AutoCloseable {
    static final String TOKEN = UUID.randomUUID().toString();
    static final String ORIGIN = "http://localhost:5173";
    static final String PATH = "/__jay/voice";
    static final String SDP = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n";
    record Call(String method,String host,String origin,String connection,boolean authorized,
                boolean leaked,boolean voice,String type,String body) {}
    static final BlockingQueue<Call> calls = new LinkedBlockingQueue<>();
    static final BlockingQueue<Boolean> closed = new LinkedBlockingQueue<>();
    static final Semaphore release = new Semaphore(0);
    private final Tomcat server = new Tomcat();
    private final Path folder;

    VoiceMockAi() {
        try {
            folder = Files.createTempDirectory("voice-mock-");
            server.setBaseDir(folder.toString());
            server.setPort(0);
            server.getConnector().setProperty("address","127.0.0.1");
            var context=server.addContext("",folder.toString());
            context.addServletContainerInitializer(new WsSci(),Set.of(Events.class));
            context.addServletContainerInitializer((classes, servlet) ->
                    servlet.addServlet("voice",new MockHttp()).addMapping(PATH, PATH+"/events"),Set.of());
            server.start();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    String url() { return "http://127.0.0.1:"+server.getConnector().getLocalPort(); }

    private static class MockHttp extends HttpServlet {
        @Override protected void service(HttpServletRequest r,HttpServletResponse response) throws IOException {
            var id=r.getHeader("X-Jay-Voice-Connection-Id");
            calls.add(new Call(r.getMethod(),r.getHeader("Host"),r.getHeader("Origin"),id,
                    ("Bearer "+TOKEN).equals(r.getHeader("Authorization")),
                    r.getHeader("Cookie")!=null || r.getHeader("X-CSRF-TOKEN")!=null || r.getHeader("X-Forwarded-For")!=null,
                    "1".equals(r.getHeader("X-Jay-Voice")),r.getContentType(),
                    new String(r.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)));
            response.setContentType("application/json");
            response.setHeader("Set-Cookie","ai=private");
            if ("redirect".equals(id)) {
                response.sendRedirect("/__jay/voice");
            } else if ("slow".equals(id)) {
                try { release.tryAcquire(8,TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                response.getWriter().write("{\"sdp\":\"answer\",\"limit\":120}");
            } else if ("busy".equals(id)) {
                response.setStatus(409);
                response.getWriter().write("{\"error\":\"busy\"}");
            } else if ("oversize".equals(id)) {
                response.getWriter().write("x".repeat(300000));
            } else if ("GET".equals(r.getMethod())) {
                response.getWriter().write("{\"limit\":120}");
            } else {
                response.getWriter().write("{\"sdp\":\"answer\",\"limit\":120}");
            }
        }
    }

    public static class Capture extends ServerEndpointConfig.Configurator {
        @Override public void modifyHandshake(ServerEndpointConfig cfg,HandshakeRequest request,HandshakeResponse response) {
            Map<String,List<String>> h=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            h.putAll(request.getHeaders());
            calls.add(new Call("WS",h.get("Host").getFirst(),h.get("Origin").getFirst(),null,
                    List.of("Bearer "+TOKEN).equals(h.get("Authorization")),
                    h.containsKey("Cookie") || h.containsKey("X-CSRF-TOKEN"),false,null,""));
        }
    }

    @ServerEndpoint(value=PATH+"/events",configurator=Capture.class)
    public static class Events {
        @OnMessage public void onMessage(Session session,String value) throws IOException {
            if ("close".equals(value)) {
                session.close(new CloseReason(CloseReason.CloseCodes.VIOLATED_POLICY,"test"));
            } else {
                var sender=session.getBasicRemote();
                sender.sendText("{\"type\":\"caption\",",false);
                sender.sendText("\"data\":"+value+"}",true);
            }
        }
        @OnClose public void onClose(Session session) { closed.add(true); }
    }

    @Override public void close() throws Exception {
        server.stop();
        server.destroy();
        try (var tree=Files.walk(folder)) {
            for (var p:tree.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
