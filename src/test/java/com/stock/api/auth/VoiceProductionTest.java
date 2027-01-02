package com.stock.api.auth;

import com.stock.api.kis.MockKisConfig;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@DirtiesContext
@ActiveProfiles({"prod","google"})
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
@SpringBootTest(properties={
        "TERMS_VERSION=voice-test","GOOGLE_CLIENT_ID=fixture","GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://just-say.me/login/oauth2/code/google",
        "MARKET_EXECUTIONS_ENABLED=false","MARKET_COLLECTOR_ENABLED=false","ORDERS_LIVE_ENABLED=false",
        "VOICE_RELAY_ENABLED=true","VOICE_AI_URL=http://ai.jay-load.svc.cluster.local:8000",
        "VOICE_ALLOWED_ORIGIN=https://just-say.me"})
class VoiceProductionTest {
    @DynamicPropertySource static void token(DynamicPropertyRegistry properties) {
        String secret = UUID.randomUUID().toString();
        properties.add("VOICE_BACKEND_TOKEN", () -> secret);
    }

    // Exercise only local rejection branches. A passing test makes no upstream connection.
    @Test @Transactional void guardsSurviveProductionProfileAndNeverNeedBrokerAccount(
            @Autowired MockMvc mvc, @Autowired JdbcTemplate db) throws Exception {
        var owner=db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id",Long.class);
        var member=new AccountSession(owner,true);
        var session=new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE,member);
        mvc.perform(get("/__jay/voice")).andExpect(status().isUnauthorized());
        mvc.perform(get("/__jay/voice/events")).andExpect(status().isUnauthorized());
        mvc.perform(post("/__jay/voice").session(session).header("Origin","https://just-say.me")
                .header("X-Jay-Voice","1").contentType("application/sdp").content("v=0"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(get("/__jay/voice").session(session).header("Origin","http://localhost:5173")
                .header("X-Jay-Voice","1")).andExpect(status().isForbidden());
        mvc.perform(get("/__jay/voice/other").session(session)).andExpect(status().isNotFound());
    }
}
