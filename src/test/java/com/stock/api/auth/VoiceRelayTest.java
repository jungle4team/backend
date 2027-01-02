package com.stock.api.auth;

import com.stock.api.kis.MockKisConfig;
import jakarta.servlet.http.HttpSession;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.web.bind.annotation.*;
import static com.stock.api.auth.VoiceMockAi.*;
import static org.junit.jupiter.api.Assertions.*;

@DirtiesContext
@ActiveProfiles({"local","google"})
@Import({MockKisConfig.class,VoiceRelayTest.Login.class})
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "server.address=127.0.0.1","TERMS_VERSION=voice-test","GOOGLE_CLIENT_ID=fixture",
        "GOOGLE_CLIENT_SECRET=fixture","VOICE_RELAY_ENABLED=true","market.executions.enabled=false",
        "orders.live.enabled=false","market.websocket.enabled=false"})
class VoiceRelayTest {
    static final VoiceMockAi ai=new VoiceMockAi();

    @DynamicPropertySource static void config(DynamicPropertyRegistry props) {
        props.add("VOICE_AI_URL",ai::url);
        props.add("VOICE_ALLOWED_ORIGIN",()->ORIGIN);
        props.add("VOICE_BACKEND_TOKEN",()->TOKEN);
    }

    @TestConfiguration(proxyBeanMethods=false)
    @RestController
    static class Login {
        @PostMapping("/_test/voice-login/{id}/{consent}")
        String login(HttpSession session,@PathVariable long id,@PathVariable boolean consent) {
            var member=new AccountSession(id,consent);
            session.setAttribute(AccountSession.ATTRIBUTE,member);
            return member.csrfToken();
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    final HttpClient browser=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
    private long user;
    private String csrf;

    @BeforeEach void reset() { calls.clear(); closed.clear(); }
    @AfterEach void clean() {
        browser.shutdownNow();
        if (user!=0) db.update("DELETE FROM users WHERE id=?",user);
    }
    @AfterAll static void shutdown() throws Exception { ai.close(); }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(10));
    }
    HttpResponse<String> send(HttpRequest.Builder req) throws Exception {
        return browser.send(req.build(),HttpResponse.BodyHandlers.ofString());
    }
    void login(boolean consent) throws Exception {
        user=db.queryForObject("INSERT INTO users(status) VALUES (?) RETURNING id",Long.class,consent?"ACTIVE":"PENDING");
        var response=send(request("/_test/voice-login/"+user+"/"+consent).POST(HttpRequest.BodyPublishers.noBody()));
        assertEquals(200,response.statusCode());
        csrf=response.body();
    }
    HttpRequest.Builder post(String origin,String id,String body) {
        var builder=request(PATH).header("X-Jay-Voice","1").header("Content-Type","application/sdp")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if(origin!=null) builder.header("Origin",origin);
        if(id!=null) builder.header("X-Jay-Voice-Connection-Id",id);
        if(csrf!=null) builder.header("X-CSRF-TOKEN",csrf);
        return builder;
    }
    Call call(String method) throws Exception {
        var received=calls.poll(3,TimeUnit.SECONDS);
        assertNotNull(received);
        assertEquals(method,received.method());
        assertEquals(URI.create(ai.url()).getAuthority(),received.host());
        assertTrue(received.authorized());
        assertFalse(received.leaked());
        return received;
    }

    @Test void preservesRawSdpJsonAndOptionalConnectionIdWithoutSessionSecrets() throws Exception {
        login(true);
        var get=send(request(PATH).header("X-Jay-Voice","1"));
        assertEquals(200,get.statusCode());
        assertEquals("{\"limit\":120}",get.body());
        assertNull(call("GET").origin());
        var answer=send(post(ORIGIN,"test-id_9",SDP).header("Authorization","Bearer browser")
                .header("X-Forwarded-For","192.0.2.42"));
        assertEquals(200,answer.statusCode());
        assertEquals("{\"sdp\":\"answer\",\"limit\":120}",answer.body());
        assertTrue(answer.headers().firstValue("set-cookie").isEmpty());
        var received=call("POST");
        assertEquals("test-id_9",received.connection());
        assertEquals(ORIGIN,received.origin());
        assertTrue(received.voice());
        assertEquals("application/sdp",received.type());
        assertEquals(SDP,received.body());
        assertEquals(200,send(post(ORIGIN,null,SDP)).statusCode());
        assertNull(call("POST").connection());
    }

    @Test void rejectsUnauthenticatedAndPendingMembers() throws Exception {
        assertEquals(401,send(request(PATH)).statusCode());
        rejected(ORIGIN,401);
        login(false);
        assertEquals(403,send(request(PATH).header("X-Jay-Voice","1")).statusCode());
        rejected(ORIGIN,403);
        assertTrue(calls.isEmpty());
    }

    @Test void deniesInvalidOriginCsrfAndPayloadBeforeContactingAi() throws Exception {
        login(true);
        var forbidden=send(post(ORIGIN,null,SDP).setHeader("X-CSRF-TOKEN","wrong"));
        assertEquals(403,forbidden.statusCode());
        assertTrue(forbidden.body().contains("CSRF_INVALID"));
        assertEquals(403,send(request(PATH)).statusCode());
        assertEquals(403,send(post(null,null,SDP)).statusCode());
        assertEquals(403,send(post("https://elsewhere.invalid",null,SDP)).statusCode());
        assertEquals(400,send(request(PATH+"?token=x").header("X-Jay-Voice","1")).statusCode());
        assertEquals(415,send(post(ORIGIN,null,SDP).setHeader("Content-Type","text/plain")).statusCode());
        assertEquals(413,send(post(ORIGIN,null,"x".repeat(65537))).statusCode());
        rejected(null,403);
        rejected("https://elsewhere.invalid",403);
        assertTrue(calls.isEmpty());
    }

    @Test void preservesErrorsAndRefusesRedirectOrOversizeReplyWithoutRetry() throws Exception {
        login(true);
        var busy=send(post(ORIGIN,"busy",SDP));
        assertEquals(409,busy.statusCode());
        assertEquals("{\"error\":\"busy\"}",busy.body());
        call("POST");
        assertEquals(502,send(post(ORIGIN,"redirect",SDP)).statusCode());
        call("POST");
        assertEquals(502,send(post(ORIGIN,"oversize",SDP)).statusCode());
        call("POST");
        assertTrue(calls.isEmpty());
    }

    @Test void limitsPaidStartsPerMemberButDoesNotCountRefusals() throws Exception {
        login(true);
        for (int i=0;i<3;i++) assertEquals(409,send(post(ORIGIN,"busy",SDP)).statusCode());
        for (int i=0;i<10;i++) assertEquals(200,send(post(ORIGIN,null,SDP)).statusCode());
        calls.clear();
        var limited=send(post(ORIGIN,null,SDP));
        assertEquals(429,limited.statusCode());
        assertTrue(limited.body().startsWith("{\"error\":\"음성은 1시간에 10번"),limited.body());
        assertTrue(calls.isEmpty());
        assertEquals(200,send(request(PATH).header("X-Jay-Voice","1")).statusCode());
    }

    @Test void oneMemberCannotPrepareTwoSessionsAtOnce() throws Exception {
        login(true);
        release.drainPermits();
        var first=browser.sendAsync(post(ORIGIN,"slow",SDP).build(),HttpResponse.BodyHandlers.ofString());
        call("POST");
        var second=send(post(ORIGIN,null,SDP));
        assertEquals(409,second.statusCode());
        assertEquals("{\"error\":\"이미 음성 연결을 준비 중이에요.\"}",second.body());
        assertTrue(calls.isEmpty());
        release.release();
        assertEquals(200,first.get(5,TimeUnit.SECONDS).statusCode());
        assertEquals(200,send(post(ORIGIN,null,SDP)).statusCode());
    }

    @Test void fourthTabIsRefusedWithoutTouchingTheOthers() throws Exception {
        login(true);
        var first=new Listener();
        var ws=open(ORIGIN,first).get(6,TimeUnit.SECONDS);
        for (int i=0;i<2;i++) open(ORIGIN,new Listener()).get(6,TimeUnit.SECONDS);
        for (int i=0;i<3;i++) call("WS");
        var fourth=new Listener();
        open(ORIGIN,fourth).get(6,TimeUnit.SECONDS);
        assertEquals(1013,fourth.code.get(5,TimeUnit.SECONDS));
        assertTrue(calls.isEmpty());
        ws.sendText("1",true).join();
        assertEquals("{\"type\":\"caption\",\"data\":1}",first.events.poll(5,TimeUnit.SECONDS));
    }

    private CompletableFuture<WebSocket> open(String origin,WebSocket.Listener listener) {
        var builder=browser.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5));
        if(origin!=null) builder.header("Origin",origin);
        return builder.buildAsync(URI.create("ws://127.0.0.1:"+port+PATH+"/events"),listener);
    }
    private void rejected(String origin,int expected) {
        var e=assertThrows(ExecutionException.class,()->open(origin,new WebSocket.Listener(){}).get(6,TimeUnit.SECONDS));
        assertEquals(expected,assertInstanceOf(WebSocketHandshakeException.class,e.getCause()).getResponse().statusCode());
    }

    static class Listener implements WebSocket.Listener {
        final BlockingQueue<String> events=new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> code=new CompletableFuture<>();
        public CompletionStage<?> onText(WebSocket ws,CharSequence text,boolean last) {
            events.add(text.toString());
            ws.request(1);
            return null;
        }
        public CompletionStage<?> onClose(WebSocket ws,int status,String reason) {
            code.complete(status);
            return null;
        }
    }

    @Test void twoWayTextAndLogoutClosesBothSockets() throws Exception {
        login(true);
        var listener=new Listener();
        var ws=open(ORIGIN,listener).get(6,TimeUnit.SECONDS);
        assertEquals(ORIGIN,call("WS").origin());
        ws.sendText("\"삼성",false).join();
        ws.sendText("전자\"",true).join();
        assertEquals("{\"type\":\"caption\",\"data\":\"삼성전자\"}",listener.events.poll(5,TimeUnit.SECONDS));
        assertEquals(204,send(request("/api/auth/logout").header("X-CSRF-TOKEN",csrf)
                .POST(HttpRequest.BodyPublishers.noBody())).statusCode());
        assertEquals(1008,listener.code.get(5,TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE,closed.poll(5,TimeUnit.SECONDS));
    }

    @Test void simultaneousTabsDoNotCrossRouteAndClosingOneKeepsTheOther() throws Exception {
        login(true);
        var one = new Listener();
        var two = new Listener();
        var a = open(ORIGIN,one).get(6,TimeUnit.SECONDS);
        call("WS");
        var b = open(ORIGIN,two).get(6,TimeUnit.SECONDS);
        call("WS");
        a.sendText("1",true).join();
        b.sendText("2",true).join();
        assertEquals("{\"type\":\"caption\",\"data\":1}",one.events.poll(5,TimeUnit.SECONDS));
        assertEquals("{\"type\":\"caption\",\"data\":2}",two.events.poll(5,TimeUnit.SECONDS));
        a.sendClose(1000,"").join();
        assertEquals(Boolean.TRUE,closed.poll(5,TimeUnit.SECONDS));
        b.sendText("3",true).join();
        assertEquals("{\"type\":\"caption\",\"data\":3}",two.events.poll(5,TimeUnit.SECONDS));
        b.sendText("x".repeat(16385),true).join();
        assertEquals(1009,two.code.get(5,TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE,closed.poll(5,TimeUnit.SECONDS));
    }

    @Test void propagatesAiClosure() throws Exception {
        login(true);
        var listener=new Listener();
        var ws=open(ORIGIN,listener).get(6,TimeUnit.SECONDS);
        call("WS");
        ws.sendText("close",true).join();
        assertEquals(1008,listener.code.get(5,TimeUnit.SECONDS));
    }
}
