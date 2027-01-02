package com.stock.api.auth;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "MARKET_EXECUTIONS_ENABLED=false", "KIS_TOKEN_REFRESH_ENABLED=false",
        "GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google", "TERMS_VERSION=v1.0",
        "spring.datasource.url=${DB_URL:jdbc:postgresql://localhost:5432/stock}",
        "spring.datasource.username=${DB_USER:stock}", "spring.datasource.password=${DB_PASSWORD:stock}"})
@ActiveProfiles({"prod", "google"})
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(com.stock.api.kis.MockKisConfig.class)
@Transactional
class ProductionSignupTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired SocialUserService users;
    @Autowired jakarta.persistence.EntityManager entities;

    private static final String SIGNUP = """
            {"termsVersion":"v1.0","agreed":{"svc":true,"risk":true,"views":true},
             "nickname":"회원","style":"장투","interests":[]}
            """;

    @Test void productionUsesPublishedVersionForSignupSessionAndActivity() throws Exception {
        long user = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        var pending = new AccountSession(user, false);
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, pending);
        String original = session.getId();
        mvc.perform(get("/api/auth/me").secure(true).session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.registered").value(false))
                .andExpect(jsonPath("$.data.termsVersion").value("v1.0"));
        mvc.perform(post("/api/auth/signup").secure(true).contentType("application/json").content(SIGNUP))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/signup").secure(true).session(session).contentType("application/json").content(SIGNUP))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(post("/api/auth/signup").secure(true).session(session).header("X-CSRF-TOKEN", pending.csrfToken())
                        .contentType("application/json").content(SIGNUP.replace("v1.0", "local-v1")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM user_consents WHERE user_id=?", Integer.class, user));
        mvc.perform(post("/api/auth/signup").secure(true).session(session).header("X-CSRF-TOKEN", pending.csrfToken())
                        .contentType("application/json").content(SIGNUP))
                .andExpect(status().isNoContent());
        assertNotEquals(original, session.getId());
        assertNotEquals(pending.csrfToken(), ((AccountSession) session.getAttribute(AccountSession.ATTRIBUTE)).csrfToken());
        entities.clear();
        mvc.perform(get("/api/auth/me").secure(true).session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.registered").value(true))
                .andExpect(jsonPath("$.data.profile.nickname").value("회원"));
        assertEquals(5, db.queryForObject("""
                SELECT count(*) FROM user_consents WHERE user_id=? AND version='v1.0'
                """, Integer.class, user));
        assertEquals(1, db.update("""
                INSERT INTO optional_activity_records(user_id,record_type,source_kinds,payload)
                VALUES (?, 'EVENT', ARRAY['views'], '{}')
                """, user));
        var member = (AccountSession) session.getAttribute(AccountSession.ATTRIBUTE);
        mvc.perform(get("/api/auth/privacy").secure(true).session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.consents.views.accepted").value(true));
        mvc.perform(delete("/api/auth/consents/views").secure(true).session(session)
                        .header("X-CSRF-TOKEN", pending.csrfToken()).header("X-Confirm-Deletion", "revoke-views-v1"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(delete("/api/auth/consents/views").secure(true).session(session)
                        .header("X-CSRF-TOKEN", member.csrfToken()).header("X-Confirm-Deletion", "wrong"))
                .andExpect(status().isBadRequest());
        assertEquals(1, db.queryForObject("SELECT count(*) FROM optional_activity_records WHERE user_id=?", Integer.class, user));
        mvc.perform(delete("/api/auth/consents/views").secure(true).session(session)
                        .header("X-CSRF-TOKEN", member.csrfToken()).header("X-Confirm-Deletion", "revoke-views-v1"))
                .andExpect(status().isNoContent());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM optional_activity_records WHERE user_id=?", Integer.class, user));
        session.invalidate();
    }

    @Test void productionRejectsLocalFallbackAndMalformedIdentifiers() {
        var env = new MockEnvironment();
        env.setActiveProfiles("prod", "google");
        for (String invalid : new String[]{"local-v1", "", " ", "other value", "x".repeat(33)}) {
            assertThrows(IllegalArgumentException.class, () -> new SignupTerms(invalid, env));
        }
    }

    @Test void databaseWithoutVersionCannotUseAnyPreviousConsent() {
        long user = users.findOrCreateGoogleUserId(UUID.randomUUID().toString());
        db.update("UPDATE users SET status='ACTIVE' WHERE id=?", user);
        db.update("INSERT INTO user_consents(user_id,version,kind,accepted) VALUES (?, 'v1.0', 'views', true)", user);
        db.queryForObject("SELECT set_config('stock.terms_version', '', true)", String.class);
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> db.update("""
                INSERT INTO optional_activity_records(user_id,record_type,source_kinds,payload)
                VALUES (?, 'EVENT', ARRAY['views'], '{}')
                """, user));
    }
}
