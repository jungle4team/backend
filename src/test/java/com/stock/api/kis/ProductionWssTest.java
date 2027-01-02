package com.stock.api.kis;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import static org.junit.jupiter.api.Assertions.*;

@DirtiesContext
@ActiveProfiles({"prod","google"})
@Import({MockKisConfig.class,ProductionWssTest.TestUplink.class})
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "server.address=127.0.0.1","server.ssl.enabled=true","server.ssl.key-store-type=PKCS12",
        "TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture","GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "MARKET_PROVIDER=kiwoom","MARKET_SERVER_SHARING_ENABLED=true","MARKET_COLLECTOR_ENABLED=true",
        "market.collector.id=test-live-wss","MARKET_EXECUTIONS_ENABLED=false",
        "MARKET_COLLECTOR_TLS_ENABLED=true","MARKET_COLLECTOR_TLS_PORT=0"})
class ProductionWssTest {
    private static final String TOKEN = UUID.randomUUID()+"-"+UUID.randomUUID();
    private static final String LIVE = UUID.randomUUID()+"-"+UUID.randomUUID();
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static Path ca;
    @LocalServerPort int main;

    @TestConfiguration(proxyBeanMethods=false)
    static class TestUplink implements WebSocketConfigurer {
        @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
            registry.addHandler(new TextWebSocketHandler() {
                @Override public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                    session.sendMessage(new TextMessage("WSS_READY"));
                }
            },"/fixture-executions");
        }
    }

    @DynamicPropertySource static void tls(DynamicPropertyRegistry props) throws Exception {
        var dir=Files.createTempDirectory("wss-fixture-");
        var store=dir.resolve("local.p12");
        ca=dir.resolve("root.pem");
        for (Path file:List.of(dir,store,ca)) file.toFile().deleteOnExit();
        var keytool=Path.of(System.getProperty("java.home"),"bin","keytool");
        var command=new ProcessBuilder(keytool.toString(),"-genkeypair","-alias","test","-keyalg","EC",
                "-storetype","PKCS12","-keystore",store.toString(),"-storepass",PASSWORD,
                "-dname","CN=test","-ext","SAN=ip:127.0.0.1,dns:localhost","-ext","BC=ca:true","-validity","1").start();
        assertTrue(command.waitFor(15,TimeUnit.SECONDS));
        assertEquals(0,command.exitValue());
        var cert=java.security.KeyStore.getInstance(store.toFile(),PASSWORD.toCharArray()).getCertificate("test");
        Files.write(ca,cert.getEncoded());
        props.add("server.ssl.key-store",()->store.toUri().toString());
        props.add("server.ssl.key-store-password",()->PASSWORD);
        props.add("MARKET_COLLECTOR_TLS_KEY_STORE",store::toString);
        props.add("MARKET_COLLECTOR_TLS_PASSWORD",()->PASSWORD);
        props.add("market.collector.token",()->TOKEN);
        props.add("market.collector.live-token",()->LIVE);
    }

    private static class Listener implements WebSocket.Listener {
        final BlockingQueue<String> messages=new LinkedBlockingQueue<>();
        @Override public CompletionStage<?> onText(WebSocket ws,CharSequence text,boolean last) {
            messages.add(text.toString()); ws.request(1); return null;
        }
    }

    @Test void outboundSocketTrustIsOptInAndReconnectsWithoutBrokerCredentials() throws Exception {
        var env=new MockEnvironment();
        env.setActiveProfiles("prod","google");
        env.setProperty("market.executions.enabled","true");
        env.setProperty("kis.websocket-uri","wss://127.0.0.1:"+main+"/fixture-executions");
        try (var untrusted=new KisMarketClient(env)) {
            var failed=assertThrows(CompletionException.class,()->untrusted.connect(new Listener()).join());
            assertInstanceOf(SSLHandshakeException.class,failed.getCause());
        }
        env.setProperty("kis.websocket-ca-file",ca.toString());
        try (var client=new KisMarketClient(env)) {
            for (int i=0; i<2; i++) {
                var listener=new Listener();
                var ws=client.connect(listener).get(6,TimeUnit.SECONDS);
                try { assertEquals("WSS_READY",listener.messages.poll(5,TimeUnit.SECONDS)); }
                finally { ws.abort(); }
            }
        }
    }

    @Test void isolatedCollectorRequiresSecondTokenAndCannotServeMemberApi(
            @Autowired WebServerApplicationContext context,@Autowired JdbcTemplate db) throws Exception {
        var server=(TomcatWebServer)context.getWebServer();
        int port=Arrays.stream(server.getTomcat().getService().findConnectors())
                .mapToInt(c->c.getLocalPort()).filter(p->p>0 && p!=main).findFirst().orElseThrow();
        String host="127.0.0.1:"+port;
        var uri=URI.create("wss://"+host+"/internal/kiwoom/v1");
        try (var client=KisSocketTrust.client(ca.toString())) {
            for (var url:List.of("https://"+host+"/api/health","https://127.0.0.1:"+main+"/internal/kiwoom/v1")) {
                var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).build();
                assertEquals(404,client.send(request,HttpResponse.BodyHandlers.discarding()).statusCode());
            }
            var listener=new Listener();
            var failed=assertThrows(CompletionException.class,()->client.newWebSocketBuilder()
                    .header("Authorization","Bearer "+TOKEN).header("X-Collector-Id","test-live-wss")
                    .buildAsync(uri,listener).join());
            assertEquals(403,((WebSocketHandshakeException)failed.getCause()).getResponse().statusCode());
            var ws=client.newWebSocketBuilder().header("Authorization","Bearer "+TOKEN)
                    .header("X-Collector-Id","test-live-wss").header("X-Live-Feed-Token",LIVE)
                    .buildAsync(uri,listener).get(6,TimeUnit.SECONDS);
            try {
                ws.sendText("""
                        {"v":1,"type":"HELLO","source":"KIWOOM_LIVE_KRX","sessionUs":1710100000000000}
                        """,true).join();
                String response=listener.messages.poll(5,TimeUnit.SECONDS);
                assertNotNull(response);
                assertTrue(response.contains("\"ACK\""));
            } finally { ws.abort(); }
        } finally { db.update("DELETE FROM kiwoom_cursor WHERE collector='live:test-live-wss'"); }
    }
}
