package com.stock.api.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.stock.api.kis.MockKisConfig;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.client.registration.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles({"local", "google"})
@AutoConfigureMockMvc
@Import(MockKisConfig.class)
@Transactional
class GoogleLoginTests {
    private static final String CALLBACK = "/login/oauth2/code/google";
    private static final String REDIRECT = "http://localhost:5173" + CALLBACK;
    private static HttpServer provider;
    private static RSAKey signingKey;
    private static volatile String tokenResponse;
    @TestBean ClientRegistrationRepository googleClients;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired jakarta.persistence.EntityManager entities;
    @Autowired MockKisConfig.Stub kis;
    @Autowired ObjectMapper json;
    private final String subject = UUID.randomUUID().toString();

    static ClientRegistrationRepository googleClients() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("fixture").generate();
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", exchange -> {
            try (exchange) {
                String result = exchange.getRequestURI().getPath().equals("/keys")
                        ? new JWKSet(signingKey.toPublicJWK()).toString() : tokenResponse;
                byte[] data = result.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        provider.start();
        String local = "http://127.0.0.1:" + provider.getAddress().getPort();
        var google = new LoginSecurity().googleClients("fixture", "test-only", URI.create(REDIRECT),
                new MockEnvironment()).findByRegistrationId("google");
        return new InMemoryClientRegistrationRepository(ClientRegistration.withClientRegistration(google)
                .tokenUri(local + "/token").jwkSetUri(local + "/keys").build());
    }

    @AfterAll static void stop() {
        if (provider != null) provider.stop(0);
    }

    record Attempt(MockHttpSession session, String state, String nonce) {}

    private Attempt start() throws Exception {
        var result = mvc.perform(get("/oauth2/authorization/google"))
                .andExpect(status().isFound()).andReturn();
        String url = result.getResponse().getRedirectedUrl();
        assertEquals("accounts.google.com", URI.create(url).getHost());
        var params = UriComponentsBuilder.fromUriString(url).build().getQueryParams();
        assertEquals("openid", params.getFirst("scope"));
        assertEquals("S256", params.getFirst("code_challenge_method"));
        assertNotNull(params.getFirst("nonce"));
        assertEquals(REDIRECT, java.net.URLDecoder.decode(params.getFirst("redirect_uri"), StandardCharsets.UTF_8));
        return new Attempt((MockHttpSession)result.getRequest().getSession(false),
                java.net.URLDecoder.decode(params.getFirst("state"), StandardCharsets.UTF_8), params.getFirst("nonce"));
    }

    private void issue(String nonce, String audience) throws Exception {
        var now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer("https://accounts.google.com").subject(subject)
                .audience(audience).issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(120)))
                .claim("nonce", nonce).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("fixture").build(), claims);
        jwt.sign(new RSASSASigner(signingKey));
        tokenResponse = """
                {"access_token":"discard-me","token_type":"Bearer","expires_in":120,"id_token":"%s"}
                """.formatted(jwt.serialize());
    }

    private MockHttpSession finish(Attempt attempt, String target) throws Exception {
        var result = mvc.perform(get(CALLBACK).session(attempt.session()).param("state", attempt.state())
                        .param("code", "test-code"))
                .andExpect(status().isFound()).andExpect(redirectedUrl(target)).andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }

    private MockHttpSession login(String target) throws Exception {
        var attempt = start();
        issue(attempt.nonce(), "fixture");
        var session = finish(attempt, target);
        assertTrue(attempt.session().isInvalid());
        assertEquals(List.of(AccountSession.ATTRIBUTE), Collections.list(session.getAttributeNames()));
        return session;
    }

    @Test void pendingMemberCanOnlyReadOwnStatusAndLogOutWithCsrf() throws Exception {
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        var session = login("/#signup");
        var response = mvc.perform(get("/api/auth/me").session(session).param("userId", "999999999"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.registered").value(false))
                .andExpect(jsonPath("$.data.nextStep").value("AGREEMENTS"))
                .andExpect(jsonPath("$.data.kisConnected").value(false))
                .andExpect(jsonPath("$.data.orderLocked").value(true))
                .andExpect(jsonPath("$.data.csrfToken").isNotEmpty()).andReturn().getResponse();
        String body = response.getContentAsString();
        assertFalse(body.contains(subject) || body.contains("discard-me"));
        var data = json.readTree(body).path("data");
        assertEquals(db.queryForObject("SELECT user_id FROM social_accounts WHERE provider_user_id=?",
                Long.class, subject), data.path("userId").asLong());
        mvc.perform(get("/api/accounts").session(session)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
        mvc.perform(post("/api/auth/logout").session(session).header("X-CSRF-TOKEN", "wrong"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(post("/api/auth/logout").session(session)
                        .header("X-CSRF-TOKEN", data.path("csrfToken").asString()))
                .andExpect(status().isNoContent()).andExpect(content().string(""));
        assertTrue(session.isInvalid());
        mvc.perform(get("/api/auth/me").cookie(new jakarta.servlet.http.Cookie("JSESSIONID", session.getId())))
                .andExpect(status().isUnauthorized());
    }

    @Test void activeMemberUsesSameIdAndSessionForAccountAndBalance() throws Exception {
        kis.reset();
        var first = login("/#signup");
        long userId = ((AccountSession)first.getAttribute(AccountSession.ATTRIBUTE)).userId();
        db.update("UPDATE users SET status='ACTIVE' WHERE id=?", userId);
        entities.clear();
        var session = login("/#stock");
        var me = mvc.perform(get("/api/auth/me").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(userId))
                .andExpect(jsonPath("$.data.registered").value(true))
                .andExpect(jsonPath("$.data.nextStep").value("STOCK")).andReturn().getResponse();
        var token = json.readTree(me.getContentAsString()).path("data").path("csrfToken").asString();
        kis.reply(MockKisConfig.TOKEN);
        kis.reply(MockKisConfig.EMPTY);
        var result = mvc.perform(post("/api/accounts").session(session).header("X-CSRF-TOKEN", token)
                .contentType("application/json").content("""
                    {"environment":"REAL","appKey":"fixture-key","appSecret":"fixture-secret",
                     "accountNumber":"00123456","productCode":"01","htsId":"demo-user"}
                    """)).andExpect(status().isCreated()).andReturn().getResponse();
        long account = json.readTree(result.getContentAsString()).path("data").path("accountId").asLong();
        kis.reply(MockKisConfig.EMPTY);
        entities.clear();
        mvc.perform(get("/api/accounts/" + account + "/balance").session(session)).andExpect(status().isOk());
        kis.reply("""
                {"rt_cd":"0","output1":[],"ctx_area_fk100":"","ctx_area_nk100":""}
                """);
        mvc.perform(get("/api/accounts/" + account + "/orders/today").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.history.orders").isEmpty());
        mvc.perform(get("/api/auth/me").session(session)).andExpect(jsonPath("$.data.kisConnected").value(true));
        db.update("UPDATE users SET status='WITHDRAWN' WHERE id=?", userId);
        entities.clear();
        mvc.perform(get("/api/accounts").session(session)).andExpect(status().isUnauthorized());
        assertTrue(session.isInvalid());
    }

    @Test void cancellationAndInvalidStateNonceOrAudienceCannotCreateAccount() throws Exception {
        var canceled = start();
        mvc.perform(get(CALLBACK).session(canceled.session()).param("state", canceled.state())
                        .param("error", "access_denied")).andExpect(redirectedUrl("/#login"));
        assertTrue(canceled.session().isInvalid());
        var attempt = start();
        issue(attempt.nonce(), "fixture");
        assertNull(finish(new Attempt(attempt.session(), "wrong", attempt.nonce()), "/#login"));
        var second = start();
        issue("wrong", "fixture");
        assertNull(finish(second, "/#login"));
        var third = start();
        issue(third.nonce(), "another-client");
        assertNull(finish(third, "/#login"));
        var fourth = start();
        issue(fourth.nonce(), "fixture");
        tokenResponse = tokenResponse.substring(0, tokenResponse.lastIndexOf('.') + 1) + "badSignature\"}";
        assertNull(finish(fourth, "/#login"));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM social_accounts WHERE provider_user_id=?",
                Integer.class, subject));
    }

    @Test void unsolicitedCallbackCannotLogOutAnExistingMember() throws Exception {
        var session = login("/#signup");
        mvc.perform(get(CALLBACK).session(session).param("state", "unrelated").param("code", "not-a-code"))
                .andExpect(redirectedUrl("/#login"));
        mvc.perform(get("/api/auth/me").session(session)).andExpect(status().isOk());
    }

    @Test void documentationIncludesSessionAndCsrf() throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/auth/me'].get.responses['401']").exists())
                .andExpect(jsonPath("$.paths['/api/auth/me'].get.responses['200']").exists())
                .andExpect(jsonPath("$.paths['/api/auth/logout'].post.responses['204']").exists())
                .andExpect(jsonPath("$.paths['/api/auth/logout'].post.responses['403']").exists())
                .andExpect(jsonPath("$.paths['/api/auth/logout'].post.parameters[0].name").value("X-CSRF-TOKEN"));
    }
}
