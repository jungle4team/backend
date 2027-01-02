package com.stock.api.auth;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Transactional
class BuyReasonApiTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    private final MockHttpSession session = new MockHttpSession();
    private long member, account;
    private int orderNo;
    private String base, reasons, csrf;
    private UUID order;

    @BeforeEach void setUp() {
        member = db.queryForObject("INSERT INTO users DEFAULT VALUES RETURNING id", Long.class);
        account = createAccount();
        var principal = new AccountSession(member, true);
        session.setAttribute(AccountSession.ATTRIBUTE, principal);
        csrf = principal.csrfToken();
        base = "/api/accounts/" + account;
        reasons = base + "/buy-reasons";
        order = order("BUY", "FILLED", "LIMIT", null);
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state,filled_amount_krw)
                VALUES (?,2,3,0,0,'PARTIALLY_FILLED',140000),(?,5,0,0,0,'FILLED',350000)
                """, order, order);
    }

    private long createAccount() {
        long id = db.queryForObject("""
                INSERT INTO broker_accounts(user_id, broker, is_mock, account_ref)
                VALUES (?, 'KIS', false, gen_random_uuid()) RETURNING id
                """, Long.class, member);
        db.update("""
                INSERT INTO broker_account_credentials(broker_account_id,account_fingerprint,key_version,nonce,ciphertext)
                VALUES (?, uuid_send(gen_random_uuid()) || uuid_send(gen_random_uuid()), 1,
                    substring(uuid_send(gen_random_uuid()) for 12), decode(repeat('00', 17),'hex'))
                """, id);
        return id;
    }

    private UUID order(String side, String state, String kind, UUID parent) {
        return db.queryForObject("""
                INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,quantity,
                    limit_price,state,broker_branch,broker_order_no,action_kind,original_id)
                VALUES (gen_random_uuid(),?,?,gen_random_uuid(),'2026-12-28','005930',?,5,?,?,'00001',?,?,?)
                RETURNING id
                """, UUID.class, member, account, side, kind.equals("CANCEL") ? null : 70000,
                state, "%010d".formatted(++orderNo), kind, parent);
    }

    private ResultActions send(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.session(session).header("X-CSRF-TOKEN", csrf).contentType("application/json"));
    }

    private MockHttpServletRequestBuilder create(UUID target) {
        return post(reasons).content("""
                {"orderId":"%s","goal":"장기 보유","tags":["실적 성장","배당","배당"],"text":"  처음  "}
                """.formatted(target));
    }

    private String save(UUID target) throws Exception {
        var result = send(create(target)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.text").value("처음"))
                .andExpect(jsonPath("$.data.tags.length()").value(2))
                .andExpect(jsonPath("$.data.createdAt").isNotEmpty())
                .andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray()).at("/data/reasonId").asString();
    }

    @Test void keepsEveryEditAndPaginatesWithoutMovingWhenANewVersionArrives() throws Exception {
        var id = save(order);
        String url = reasons + "/" + id;
        String history = url + "/versions";
        send(put(url).content("""
                {"expectedVersion":1,"goal":"장기 보유","tags":["배당","실적 성장"],"text":"처음"}
                """)).andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1));
        for (int i = 1; i <= 22; i++) {
            send(put(url).content("""
                    {"expectedVersion":%d,"text":"수정 %d"}
                    """.formatted(i, i))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.version").value(i + 1));
        }
        send(get(history)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(10))
                .andExpect(jsonPath("$.data.items[0].version").value(23))
                .andExpect(jsonPath("$.data.items[9].version").value(14))
                .andExpect(jsonPath("$.data.nextBeforeVersion").value(14));
        send(put(url).content("""
                {"expectedVersion":23,"tags":["저평가"]}
                """)).andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(24));
        send(get(history).param("beforeVersion","14")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(10))
                .andExpect(jsonPath("$.data.items[0].version").value(13))
                .andExpect(jsonPath("$.data.items[9].version").value(4))
                .andExpect(jsonPath("$.data.nextBeforeVersion").value(4));
        send(get(history).param("beforeVersion","4")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(3))
                .andExpect(jsonPath("$.data.items[2].text").value("처음"))
                .andExpect(jsonPath("$.data.items[2].savedAt").isNotEmpty())
                .andExpect(jsonPath("$.data.nextBeforeVersion").value(org.hamcrest.Matchers.nullValue()));
        send(get(history).param("beforeVersion","11")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(10))
                .andExpect(jsonPath("$.data.nextBeforeVersion").value(org.hamcrest.Matchers.nullValue()));
        send(get(base + "/purchases/" + order)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason.version").value(24))
                .andExpect(jsonPath("$.data.reason.tags[0]").value("저평가"));
    }

    @Test void rejectsDuplicatesAndStaleWritesAndDeletesOnlyTheSelectedHistory() throws Exception {
        String id = save(order);
        String url = reasons + "/" + id;
        send(create(order)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
        String edit = """
                {"expectedVersion":1,"text":"변경"}
                """;
        send(put(url).content(edit)).andExpect(status().isOk());
        send(put(url).content(edit)).andExpect(status().isConflict());
        send(delete(url).param("expectedVersion","1")).andExpect(status().isConflict());
        send(delete(url).param("expectedVersion","2")).andExpect(status().isNoContent())
                .andExpect(content().string(""));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM trade_reason_versions WHERE reason_id=?",
                Integer.class, UUID.fromString(id)));
        send(get(base + "/purchases/" + order)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason").value(org.hamcrest.Matchers.nullValue()));
        assertNotEquals(id, save(order));
        send(get(url + "/versions")).andExpect(status().isNotFound());
        send(put(url).content(edit)).andExpect(status().isNotFound());
    }

    @Test void groupsRevisionsAndRequiresLedgerEvidenceForFillsAndTimestamps() throws Exception {
        var root = order("BUY", "CANCELED", "LIMIT", null);
        var first = order("BUY", "CANCELED", "REVISE", root);
        var revision = order("BUY", "PARTIALLY_FILLED", "REVISE", first);
        var canceled = order("BUY", "CANCELED", "CANCEL", revision);
        var unfilled = order("BUY", "OPEN", "LIMIT", null);
        var sale = order("SELL", "FILLED", "LIMIT", null);
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state)
                VALUES (?,0,0,5,0,'CANCELED'), (?,0,0,5,0,'CANCELED'),
                       (?,2,3,0,0,'PARTIALLY_FILLED'), (?,5,0,0,0,'FILLED')
                """, root, first, revision, sale);
        db.update("""
                INSERT INTO live_execution_notices(order_id,receipt_code,event_type,notice_time,quantity,price)
                VALUES (?,'01','FILL','09:05:00',2,70000), (?,'01','FILL','09:06:00',1,70000)
                """, revision, order);
        send(get(base + "/purchases").param("symbol","005930")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].orderId").value(root.toString()))
                .andExpect(jsonPath("$.data[0].boughtAt").value("2026-12-28T00:05:00Z"))
                .andExpect(jsonPath("$.data[1].boughtAt").value(org.hamcrest.Matchers.nullValue()));
        var id = save(revision);
        send(get(base + "/purchases/" + root)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason.reasonId").value(id))
                .andExpect(jsonPath("$.data.reason.orderId").value(root.toString()));
        send(create(root)).andExpect(status().isConflict());
        send(create(unfilled)).andExpect(status().isConflict());
        send(create(sale)).andExpect(status().isNotFound());
        send(create(canceled)).andExpect(status().isNotFound());
        send(get(base + "/purchases").param("symbol","005930").param("limit","1"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].reasonId").value(id));
    }

    @Test void waitsForEarlierOriginalFillBeforeDatingTheRevisedPurchase() throws Exception {
        var root = order("BUY", "CANCELED", "LIMIT", null);
        var revision = order("BUY", "FILLED", "REVISE", root);
        db.update("UPDATE live_orders SET quantity=4 WHERE id=?", revision);
        db.update("""
                INSERT INTO live_execution_notices(order_id,receipt_code,event_type,notice_time,quantity,price)
                VALUES (?,'01','FILL','09:01:00',1,70000), (?,'01','FILL','09:05:00',4,70000),
                       (?,'01','FILL','09:03:00',5,70000)
                """, root, revision, order);
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state,filled_amount_krw)
                VALUES (?,4,0,0,0,'FILLED',280000)
                """, revision);

        String reason = save(revision);
        send(get(base + "/purchases/" + root)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason.reasonId").value(reason))
                .andExpect(jsonPath("$.data.boughtAt").value(org.hamcrest.Matchers.nullValue()));
        send(get(base + "/purchases").param("symbol", "005930")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].orderId").value(order.toString()))
                .andExpect(jsonPath("$.data[1].orderId").value(root.toString()))
                .andExpect(jsonPath("$.data[1].boughtAt").value(org.hamcrest.Matchers.nullValue()));

        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state,filled_amount_krw)
                VALUES (?,1,0,4,0,'CANCELED',70000)
                """, root);
        send(get(base + "/purchases/" + revision)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.boughtAt").value("2026-12-28T00:01:00Z"));
        send(get(base + "/purchases").param("symbol", "005930")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].boughtAt").value("2026-12-28T00:01:00Z"));
    }

    @Test void doesNotTreatAnUnconfirmedNoticeOrAMismatchedLedgerAsAFill() throws Exception {
        var unconfirmed = order("BUY", "FILLED", "LIMIT", null);
        db.update("""
                INSERT INTO live_execution_notices(order_id,receipt_code,event_type,notice_time,quantity,price)
                VALUES (?,'01','FILL','09:05:00',5,70000)
                """, unconfirmed);
        send(create(unconfirmed)).andExpect(status().isConflict());
        db.update("""
                INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state)
                VALUES (?,4,0,0,0,'FILLED')
                """, unconfirmed);
        send(create(unconfirmed)).andExpect(status().isConflict());
        send(get(base + "/purchases").param("symbol","005930")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].orderId").value(order.toString()));
    }

    @Test void protectsTheAccountAndRefusesUntrustedOwnerParameters() throws Exception {
        mvc.perform(create(order).contentType("application/json")).andExpect(status().isUnauthorized());
        mvc.perform(create(order).session(session).contentType("application/json"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        var denied = new MockHttpSession();
        denied.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(member, false));
        mvc.perform(get(base + "/purchases/" + order).session(denied)).andExpect(status().isForbidden());
        var id = save(order);
        String differentAccount = "/api/accounts/" + createAccount();
        send(get(differentAccount + "/purchases/" + order)).andExpect(status().isNotFound());
        send(get(differentAccount + "/buy-reasons/" + id + "/versions")).andExpect(status().isNotFound());
        var other = new MockHttpSession();
        var otherMember = new AccountSession(member + 1, true);
        other.setAttribute(AccountSession.ATTRIBUTE, otherMember);
        mvc.perform(get(reasons + "/" + id + "/versions").param("userId", String.valueOf(member))
                .param("buyer.userId", String.valueOf(member)).session(other)).andExpect(status().isNotFound());
        mvc.perform(delete(reasons + "/" + id).param("expectedVersion", "1").session(other)
                .header("X-CSRF-TOKEN", otherMember.csrfToken())).andExpect(status().isNotFound());
        db.update("UPDATE broker_accounts SET disconnected_at=now() WHERE id=?", account);
        send(get(reasons + "/" + id + "/versions")).andExpect(status().isNotFound());
        send(get(base + "/purchases/" + order)).andExpect(status().isNotFound());
    }

    @Test void rejectsInvalidContentAndPagination() throws Exception {
        for (String input : new String[]{"\"goal\":\"장기 보유\"", "\"tags\":[null]", "\"tags\":[\"없는 태그\"]",
                "\"goal\":\"없는 목적\",\"tags\":[\"배당\"]", "\"text\":\"   \"",
                "\"text\":\"" + "가".repeat(301) + "\""}) {
            send(post(reasons).content("{\"orderId\":\"" + order + "\"," + input + "}"))
                    .andExpect(status().isBadRequest());
        }
        send(get(base + "/purchases").param("symbol","005930").param("limit","101"))
                .andExpect(status().isBadRequest());
        send(get(base + "/purchases").param("symbol","bad")).andExpect(status().isBadRequest());
        String url = reasons + "/" + save(order);
        send(get(url + "/versions").param("beforeVersion","0")).andExpect(status().isBadRequest());
        send(put(url).content("{\"text\":\"수정\"}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        send(delete(url)).andExpect(status().isBadRequest());
    }
}
