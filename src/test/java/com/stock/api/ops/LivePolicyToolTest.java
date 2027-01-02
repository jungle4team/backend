package com.stock.api.ops;

import com.stock.api.kis.MockKisConfig;
import com.stock.api.market.quote.KrxSessions;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

@DirtiesContext
@ActiveProfiles({"prod","google"})
@Import(MockKisConfig.class)
@SpringBootTest(properties={"TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture","GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "MARKET_EXECUTIONS_ENABLED=false","orders.live.recovery-initial-delay=3600000"})
class LivePolicyToolTest {
    @Autowired JdbcTemplate db;
    @Autowired KrxSessions calendar;
    private final JsonMapper json = new JsonMapper();
    private LivePolicyTool tool;
    private long user,account;
    private static final String DAY="2027-01-07";

    @BeforeEach void setup() {
        tool = new LivePolicyTool(db,calendar,Clock.fixed(Instant.parse("2027-01-06T15:01:00Z"),ZoneOffset.UTC));
        user=db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id",Long.class);
        for (String kind:List.of("svc","risk"))
            db.update("INSERT INTO user_consents(user_id,version,kind,accepted) VALUES (?,'local-v1',?,true)",user,kind);
        account=connect();
        db.update("""
                INSERT INTO stocks(market,symbol,isin,name,stock_type)
                VALUES ('KOSPI','Z994Q1','X','fixture','COMMON')
                """);
    }

    private long connect() {
        long id=db.queryForObject("""
                INSERT INTO broker_accounts(user_id,broker,is_mock,account_ref)
                VALUES (?,'KIS',false,gen_random_uuid()) RETURNING id
                """,Long.class,user);
        db.update("""
                INSERT INTO broker_account_credentials(broker_account_id,account_fingerprint,key_version,nonce,ciphertext)
                VALUES (?,sha256(uuid_send(gen_random_uuid())),1,substring(uuid_send(gen_random_uuid()) for 12),decode(repeat('00',24),'hex'))
                """,id);
        return id;
    }

    @AfterEach void cleanup() {
        db.update("DELETE FROM live_trading_permissions WHERE user_id=?",user);
        db.update("DELETE FROM live_buy_limits WHERE user_id=?",user);
        db.update("DELETE FROM broker_account_credentials WHERE broker_account_id IN (SELECT id FROM broker_accounts WHERE user_id=?)",user);
        db.update("DELETE FROM broker_accounts WHERE user_id=?",user);
        assertEquals(0,count("live_permission_audit"));
        db.update("DELETE FROM users WHERE id=?",user);
        db.update("DELETE FROM stocks WHERE symbol='Z994Q1'");
    }
    private int count(String table) {
        return db.queryForObject("SELECT count(*) FROM "+table+" WHERE user_id=?",Integer.class,user);
    }
    private ObjectNode request(String action,long version) {
        var o=json.createObjectNode().put("action",action).put("day",DAY).put("ticket","OPS-1")
                .put("revision",version).put("userId",user).put("accountId",account);
        if (Set.of("ISSUE","BUDGET").contains(action))
            o.put("perOrder",20000).put("dailyAmount",50000).put("dailyOrders",3);
        if (Set.of("ISSUE","REPLACE").contains(action))
            o.putArray("symbols").addObject().put("symbol","Z994Q1").put("maxQuantity",2).put("nxtEnabled",false);
        return o;
    }

    @Test void planRollbackIssueUnlockLockRevokeAndNextDay() {
        assertFalse(tool.run(request("ISSUE",0),false).applied());
        assertEquals(0,count("live_buy_limits"));
        assertEquals(0,count("live_permission_audit"));
        long v=tool.run(request("ISSUE",0),true).revision();
        assertTrue(db.queryForObject("SELECT locked FROM live_trading_permissions WHERE user_id=?",Boolean.class,user));
        assertThrows(IllegalArgumentException.class,()->tool.run(request("UNLOCK",0),true));
        long unlocked=tool.run(request("UNLOCK",v),true).revision();
        assertFalse(db.queryForObject("SELECT locked FROM live_trading_permissions WHERE user_id=?",Boolean.class,user));
        var change=request("REPLACE",unlocked);
        ((ObjectNode)change.get("symbols").get(0)).put("maxQuantity",4).put("nxtEnabled",true);
        long edited=tool.run(change,true).revision();
        assertEquals(4,db.queryForObject("SELECT max_quantity FROM live_symbol_limits WHERE user_id=? AND nxt_enabled",Long.class,user));
        long locked=tool.run(request("LOCK",edited),true).revision();
        tool.run(request("REVOKE",locked),true);
        assertEquals(0,count("live_symbol_limits"));
        assertEquals(1,count("live_buy_limits"));
        assertEquals(5,count("live_permission_audit"));
        tool.run(request("ISSUE",0).put("day","2027-01-08"),true);
        assertTrue(db.queryForObject("SELECT locked FROM live_trading_permissions WHERE user_id=?",Boolean.class,user));
    }

    @Test void concurrentOperatorsCannotBothApplyTheSameRevision() throws Exception {
        long revision=tool.run(request("ISSUE",0),true).revision();
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Boolean> call=()->{
                try { return tool.run(request("UNLOCK",revision),true).applied(); }
                catch (IllegalArgumentException refused) {
                    assertTrue(refused.getMessage().startsWith("Stale revision"));
                    return false;
                }
            };
            var one=pool.submit(call);
            var two=pool.submit(call);
            assertNotEquals(one.get(),two.get());
            assertEquals(2,count("live_permission_audit"));
        }
    }

    @Test void sharedBudgetCannotResetLossLock() {
        long v=tool.run(request("ISSUE",0),true).revision();
        db.update("UPDATE live_buy_limits SET loss_limit_reached=true WHERE user_id=?",user);
        long another=connect();
        assertThrows(IllegalArgumentException.class,()->tool.run(request("ISSUE",v).put("accountId",another).put("dailyOrders",4),true));
        long next=tool.run(request("ISSUE",v).put("accountId",another),true).revision();
        tool.run(request("BUDGET",next).put("dailyAmount",70000),true);
        assertTrue(db.queryForObject("""
                SELECT daily_amount=70000 AND daily_orders=3 AND loss_limit_reached
                FROM live_buy_limits WHERE user_id=?
                """,Boolean.class,user));
    }

    @Test void mixedOrAmbiguousConsentVersionsCannotAuthorizeTrading() {
        db.update("UPDATE user_consents SET version='other' WHERE user_id=? AND kind='risk'",user);
        assertThrows(IllegalArgumentException.class,()->tool.run(request("ISSUE",0),true));
        db.update("INSERT INTO user_consents(user_id,version,kind,accepted) VALUES (?,'local-v1','risk',true)",user);
        assertThrows(IllegalArgumentException.class,()->tool.run(request("ISSUE",0),true));
        assertEquals(0,count("live_trading_permissions"));
        assertEquals(0,count("live_permission_audit"));
    }

    @Test void wrongOwnerBadDateMissingConsentAndInvalidSymbolFailClosed() {
        for (var bad:List.of(request("ISSUE",0).put("userId",user+1),request("ISSUE",0).put("day","2027-01-06"),
                request("ISSUE",0).put("day","2027-01-09"),request("ISSUE",0).put("locked",false),
                request("ISSUE",0).put("perOrder",-1))) {
            assertThrows(IllegalArgumentException.class,()->tool.run(bad,true));
        }
        var bad=request("ISSUE",0);
        ((ObjectNode)bad.get("symbols").get(0)).put("symbol","ZX9Q99");
        assertThrows(IllegalArgumentException.class,()->tool.run(bad,true));
        db.update("DELETE FROM user_consents WHERE user_id=?",user);
        assertThrows(IllegalArgumentException.class,()->tool.run(request("ISSUE",0),true));
        assertEquals(0,count("live_buy_limits"));
        assertEquals(0,count("live_permission_audit"));
    }

    @Test void bundledAndOverlaidHours(@TempDir Path dir) throws Exception {
        assertEquals(calendar.sessions(),LivePolicyTool.schedule(null).sessions());
        assertEquals(LocalTime.of(10,0),calendar.sessions().get(LocalDate.parse("2027-01-04")).open());
        assertTrue(calendar.sessions().containsKey(LocalDate.parse("2027-01-29")));
        Path file=dir.resolve("sessions.csv");
        String body="date,open,close\n2027-01-07,CLOSED,\n2027-01-08,10:30,16:00\n2027-02-01,09:00,15:30\n";
        Files.writeString(file,body);
        var schedule=LivePolicyTool.schedule(file.toString());
        assertEquals("CLOSED",schedule.describe(LocalDate.parse(DAY)));
        assertEquals("UNCONFIGURED",schedule.describe(LocalDate.parse("2027-02-02")));
        assertEquals("CLOSED",schedule.describe(LocalDate.parse("2027-01-01")));
        var merged=schedule.sessions();
        assertFalse(merged.containsKey(LocalDate.parse(DAY)));
        assertEquals(LocalTime.of(10,30),merged.get(LocalDate.parse("2027-01-08")).open());
        assertTrue(merged.containsKey(LocalDate.parse("2027-02-01")));
        for (String row:List.of("2027-01-07,09:00,15:30","2027-01-11,15:30,09:00","2027-01-09,09:00,15:30")) {
            Files.writeString(file,body+row);
            var error=assertThrows(org.springframework.boot.context.properties.bind.BindException.class,
                    ()->LivePolicyTool.schedule(file.toString()));
            assertInstanceOf(IllegalArgumentException.class,error.getCause().getCause());
        }
    }
}
