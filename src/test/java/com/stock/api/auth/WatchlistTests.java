package com.stock.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"GOOGLE_CLIENT_ID=test-client", "GOOGLE_CLIENT_SECRET=test-secret"})
@ActiveProfiles("google")
@AutoConfigureMockMvc
@Transactional
class WatchlistTests {
    private static final String LIST = "/api/watchlists";
    private static final String ITEM = LIST + "/{stockId}";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    private AccountSession owner;
    private long stock;

    @BeforeEach
    void setup() {
        owner = member("ACTIVE");
        stock = listing("KOSDAQ", "0001A0");
    }

    private AccountSession member(String status) {
        long id = db.queryForObject("INSERT INTO users(status) VALUES (?) RETURNING id", Long.class, status);
        return new AccountSession(id, status.equals("ACTIVE"));
    }

    private long listing(String market, String symbol) {
        return db.queryForObject("""
                INSERT INTO stocks(market, symbol, isin, name, stock_type)
                VALUES (?, ?, 'KR7000000000', '관심종목 테스트', 'COMMON') RETURNING id
                """, Long.class, market, symbol);
    }

    private MockHttpServletRequestBuilder as(AccountSession login, MockHttpServletRequestBuilder request) {
        return request.sessionAttr(AccountSession.ATTRIBUTE, login).header("X-CSRF-TOKEN", login.csrfToken());
    }

    @Test void usesCatalogIdWithoutBrokerAccountAndKeepsOneRowAcrossRetriesAndSessions() throws Exception {
        mvc.perform(get(LIST).sessionAttr(AccountSession.ATTRIBUTE, owner))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(get("/api/stocks").param("query", "0001A0"))
                .andExpect(jsonPath("$.data[0].id").value(stock));
        mvc.perform(as(owner, put(ITEM, stock))).andExpect(status().isNoContent()).andExpect(content().string(""));
        long second = listing("KOSPI", "010140");
        mvc.perform(as(owner, put(ITEM, second))).andExpect(status().isNoContent());
        mvc.perform(as(owner, put(ITEM, stock))).andExpect(status().isNoContent());
        var next = new AccountSession(owner.userId(), true);
        mvc.perform(as(next, get(LIST))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].symbol").value("010140"))
                .andExpect(jsonPath("$.data[1].stockId").value(stock))
                .andExpect(jsonPath("$.data[1].symbol").value("0001A0"))
                .andExpect(jsonPath("$.data[1].market").value("KOSDAQ"))
                .andExpect(jsonPath("$.data[1].active").value(true))
                .andExpect(jsonPath("$.data[1].addedAt").isString())
                .andExpect(jsonPath("$.data[1].userId").doesNotExist());
    }

    @Test void identityComesOnlyFromSessionAndDeletionIsIdempotent() throws Exception {
        var other = member("ACTIVE");
        String spoof = Long.toString(other.userId());
        mvc.perform(as(owner, put(ITEM, stock).param("userId", spoof))).andExpect(status().isNoContent());
        mvc.perform(as(other, get(LIST).param("userId", Long.toString(owner.userId()))))
                .andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(as(other, put(ITEM, stock))).andExpect(status().isNoContent());
        for (int i = 0; i < 2; i++) {
            mvc.perform(as(owner, delete(ITEM, stock).param("userId", spoof))).andExpect(status().isNoContent());
        }
        mvc.perform(as(owner, get(LIST))).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(as(other, get(LIST))).andExpect(jsonPath("$.data[0].stockId").value(stock));
        db.update("DELETE FROM users WHERE id = ?", other.userId());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM watchlists WHERE user_id = ?",
                Integer.class, other.userId()));
    }

    @Test void keepsOriginalListingAfterMarketMoveAndAllowsRemovingInactiveStock() throws Exception {
        mvc.perform(as(owner, put(ITEM, stock))).andExpect(status().isNoContent());
        db.update("UPDATE stocks SET is_active=false, name='변경된 이름' WHERE id=?", stock);
        long moved = listing("KOSPI", "0001A0");
        mvc.perform(as(owner, put(ITEM, stock))).andExpect(status().isNotFound());
        mvc.perform(as(owner, put(ITEM, moved))).andExpect(status().isNoContent());
        mvc.perform(as(owner, get(LIST))).andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[1].active").value(false))
                .andExpect(jsonPath("$.data[1].name").value("변경된 이름"));
        mvc.perform(as(owner, delete(ITEM, stock))).andExpect(status().isNoContent());
        mvc.perform(as(owner, get(LIST))).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].stockId").value(moved));
    }

    @Test void rejectsInvalidAndUnknownIds() throws Exception {
        for (String id : List.of("0", "-1", "abc", "9223372036854775808")) {
            mvc.perform(as(owner, put(ITEM, id))).andExpect(status().isBadRequest());
            mvc.perform(as(owner, delete(ITEM, id))).andExpect(status().isBadRequest());
        }
        mvc.perform(as(owner, put(ITEM, Long.MAX_VALUE))).andExpect(status().isNotFound());
        mvc.perform(as(owner, get(LIST))).andExpect(jsonPath("$.data").isEmpty());
    }

    @Test void requiresAuthenticatedConsentingMemberAndRejectsWithdrawnSession() throws Exception {
        var pending = member("PENDING");
        for (var request : List.of(get(LIST), put(ITEM, stock), delete(ITEM, stock))) {
            mvc.perform(request).andExpect(status().isUnauthorized());
            mvc.perform(as(pending, request)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
        }
        db.update("UPDATE users SET status='WITHDRAWN' WHERE id=?", owner.userId());
        mvc.perform(as(owner, get(LIST))).andExpect(status().isUnauthorized());
    }

    @Test void bothWritesRequireCsrfFromCurrentLogin() throws Exception {
        var other = member("ACTIVE");
        mvc.perform(put(ITEM, stock).sessionAttr(AccountSession.ATTRIBUTE, owner))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(as(owner, get(LIST))).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(as(owner, put(ITEM, stock))).andExpect(status().isNoContent());
        mvc.perform(delete(ITEM, stock).sessionAttr(AccountSession.ATTRIBUTE, owner)
                        .header("X-CSRF-TOKEN", other.csrfToken()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(as(owner, get(LIST))).andExpect(jsonPath("$.data.length()").value(1));
    }
}
