package com.stock.api.ops;

import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.quote.KrxSessions;
import java.io.IOException;
import java.time.*;
import java.util.*;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Standalone operator process. No web route, Spring application, scheduled jobs or broker clients. */
public final class LivePolicyTool {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final KrxSessions calendar;
    private final Clock clock;

    LivePolicyTool(JdbcTemplate db, KrxSessions calendar, Clock clock) {
        this.db = db;
        this.calendar = calendar;
        this.clock = clock;
        tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(db.getDataSource())));
        tx.setTimeout(10);
    }

    static KrxSessions schedule(String file) throws IOException {
        var env = new StandardEnvironment();
        env.getPropertySources().addLast(new ResourcePropertySource("classpath:krx-regular-sessions.properties"));
        if (file != null) env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "calendar",Map.of("market.krx.calendar-file",file)));
        return Binder.get(env).bind("market.krx", KrxSessions.class).get();
    }

    public static void main(String[] args) {
        try {
            var calendar = schedule(System.getenv("KRX_CALENDAR_FILE"));
            if (args.length == 2 && args[0].equals("calendar")) {
                var from = LocalDate.parse(args[1]);
                for (int i=0; i<14; i++) {
                    var day = from.plusDays(i);
                    System.out.println(day+" "+calendar.describe(day));
                }
                return;
            }
            require(args.length == 1 && Set.of("plan","apply").contains(args[0]), "Use calendar DATE, plan or apply");
            byte[] input = System.in.readNBytes(65537);
            require(input.length <= 65536, "Input too large");
            String url = required("POLICY_DB_URL");
            require(url.startsWith("jdbc:postgresql://"), "Expected PostgreSQL");
            var ds = new DriverManagerDataSource(url,required("POLICY_DB_USER"),required("POLICY_DB_PASSWORD"));
            var ops = new LivePolicyTool(new JdbcTemplate(ds),calendar,Clock.systemUTC());
            System.out.println(ops.run(JSON.readTree(input), args[0].equals("apply")));
        } catch (Refused failure) {
            System.err.println(failure.getMessage());
            System.exit(2);
        } catch (Exception invalid) {
            // Never log JDBC URLs, credentials, request bodies, or SQL parameters.
            System.err.println("Policy operation failed. Check input, calendar, database and privileges.");
            System.exit(1);
        }
    }

    private static String required(String key) {
        String value = System.getenv(key);
        require(value != null && !value.isBlank(), "Missing " + key);
        return value;
    }
    private static class Refused extends IllegalArgumentException {
        Refused(String message) { super(message); }
    }
    private static void require(boolean ok, String message) {
        if (!ok) throw new Refused(message);
    }
    private static long number(JsonNode node) {
        require(node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0, "Invalid integer");
        return node.longValue();
    }

    record Result(boolean applied, long revision, long userId, long accountId, LocalDate day, String action, String before, String after) {}

    Result run(JsonNode body, boolean apply) {
        require(body != null && body.isObject(), "Object required");
        String action = body.path("action").asString("");
        boolean issue = action.equals("ISSUE");
        boolean symbols = issue || action.equals("REPLACE");
        boolean budget = issue || action.equals("BUDGET");
        var fields = new HashSet<>(Set.of("userId","accountId","day","ticket","action","revision"));
        if (symbols) fields.add("symbols");
        if (budget) fields.addAll(Set.of("perOrder","dailyAmount","dailyOrders"));
        require(fields.equals(body.propertyNames()), "Unexpected or missing field");
        long user = number(body.path("userId")), account = number(body.path("accountId"));
        String ticket = body.path("ticket").asString("");
        require(body.path("ticket").isString() && ticket.matches("[A-Za-z][A-Za-z0-9_-]{1,63}"), "Invalid change ticket");
        var day = LocalDate.parse(body.path("day").asString(""));
        return tx.execute(status -> {
            db.execute("SET LOCAL lock_timeout = '3s'");
            // Same lock order as account erasure. All accounts of this member share a daily budget.
            require(!db.queryForList("SELECT id FROM users WHERE id=? FOR UPDATE",user).isEmpty(), "Unknown member");
            require(!db.queryForList("""
                    SELECT id FROM broker_accounts WHERE id=? AND user_id=? AND broker='KIS'
                    AND NOT is_mock AND disconnected_at IS NULL FOR UPDATE
                    """,account,user).isEmpty(), "Not an active owned account");
            long current = db.queryForObject("""
                    SELECT coalesce(max(revision),0) FROM live_permission_audit WHERE user_id=? AND trading_day=?
                    """, Long.class,user,day);
            require(number(body.path("revision")) == current, "Stale revision. Current revision " + current);
            if (!Set.of("LOCK","REVOKE").contains(action)) {
                LocalDate today = LocalDate.now(clock.withZone(SEOUL));
                require(!day.isBefore(today) && !day.isAfter(today.plusDays(31))
                        && calendar.sessions().containsKey(day), "Missing or expired trading session");
                require(Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM users u WHERE u.id=? AND u.status='ACTIVE'
                        AND (SELECT count(*)=2 AND count(DISTINCT c.version)=1
                             FROM user_consents c WHERE c.user_id=u.id AND c.accepted AND c.kind IN ('svc','risk')))
                        AND EXISTS (SELECT 1 FROM broker_account_credentials WHERE broker_account_id=?)
                        """,Boolean.class,user,account)), "Registration, consent or credentials missing");
            }
            String before = snapshot(user,account,day);
            if (budget) budget(body,user,day,issue);
            int changed = switch (action) {
                case "ISSUE" -> db.update("""
                        INSERT INTO live_trading_permissions(user_id,account_id,trading_day,locked)
                        VALUES (?,?,?,true) ON CONFLICT DO NOTHING
                        """,user,account,day);
                case "LOCK","UNLOCK" -> db.update("""
                        UPDATE live_trading_permissions SET locked=? WHERE user_id=? AND account_id=?
                        AND trading_day=? AND locked<>?
                        """,action.equals("LOCK"),user,account,day,action.equals("LOCK"));
                case "REVOKE" -> db.update("""
                        DELETE FROM live_trading_permissions WHERE user_id=? AND account_id=? AND trading_day=?
                        """,user,account,day);
                case "REPLACE","BUDGET" -> db.queryForList("""
                        SELECT 1 FROM live_trading_permissions WHERE user_id=? AND account_id=?
                        AND trading_day=? FOR UPDATE
                        """,user,account,day).size();
                default -> throw new Refused("Unknown action");
            };
            require(changed == 1, "Permission missing or already in requested state");
            if (symbols) replace(body.path("symbols"),user,account,day);
            String after = snapshot(user,account,day);
            require(!before.equals(after), "No change");
            if (!apply) {
                status.setRollbackOnly();
                return new Result(false,current,user,account,day,action,before,after);
            }
            long revision = db.queryForObject("""
                    INSERT INTO live_permission_audit(user_id,account_id,trading_day,ticket,action,before_state,after_state)
                    VALUES (?,?,?,?,?,?::jsonb,?::jsonb) RETURNING revision
                    """,Long.class,user,account,day,ticket,action,before,after);
            return new Result(true,revision,user,account,day,action,before,after);
        });
    }

    private void budget(JsonNode body,long user,LocalDate day,boolean issue) {
        long single=number(body.path("perOrder")), total=number(body.path("dailyAmount")), count=number(body.path("dailyOrders"));
        require(single<=total, "Per-order amount exceeds daily amount");
        if (issue) {
            db.update("""
                    INSERT INTO live_buy_limits(user_id,trading_day,per_order,daily_amount,daily_orders,loss_limit_reached)
                    VALUES (?,?,?,?,?,false) ON CONFLICT DO NOTHING
                    """,user,day,single,total,count);
            require(!db.queryForList("""
                    SELECT 1 FROM live_buy_limits WHERE user_id=? AND trading_day=?
                    AND per_order=? AND daily_amount=? AND daily_orders=? FOR UPDATE
                    """,user,day,single,total,count).isEmpty(), "Shared budget differs. Use BUDGET separately");
        } else {
            db.update("""
                    UPDATE live_buy_limits SET per_order=?,daily_amount=?,daily_orders=?
                    WHERE user_id=? AND trading_day=?
                    """,single,total,count,user,day);
        }
    }

    private void replace(JsonNode list,long user,long account,LocalDate day) {
        require(list.isArray() && !list.isEmpty(), "Invalid symbol list");
        db.update("DELETE FROM live_symbol_limits WHERE user_id=? AND account_id=? AND trading_day=?", user,account,day);
        var seen = new HashSet<String>();
        for (var item : list) {
            String symbol = item.path("symbol").asString("");
            long quantity = number(item.path("maxQuantity"));
            require(item.propertyNames().equals(Set.of("symbol","maxQuantity","nxtEnabled"))
                    && item.path("symbol").isString() && StockSymbol.valid(symbol) && seen.add(symbol)
                    && item.path("nxtEnabled").isBoolean() && quantity>0, "Invalid or duplicate symbol");
            require(db.update("""
                    INSERT INTO live_symbol_limits(user_id,account_id,trading_day,symbol,max_quantity,nxt_enabled)
                    SELECT ?,?,?,?,?,? WHERE (SELECT count(*) FROM stocks WHERE symbol=? AND is_active
                         AND currency='KRW' AND stock_type IN ('COMMON','PREFERRED'))=1
                    """,user,account,day,symbol,quantity,item.path("nxtEnabled").booleanValue(),symbol)==1,
                    "Unsupported instrument");
        }
    }

    private String snapshot(long user,long account,LocalDate day) {
        return db.queryForObject("""
                SELECT jsonb_build_object('locked',(SELECT locked FROM live_trading_permissions
                    WHERE user_id=? AND account_id=? AND trading_day=?),
                    'budget',(SELECT jsonb_build_array(per_order,daily_amount,daily_orders) FROM live_buy_limits
                    WHERE user_id=? AND trading_day=?),
                    'symbols',(SELECT jsonb_object_agg(symbol,jsonb_build_array(max_quantity,nxt_enabled))
                    FROM live_symbol_limits WHERE user_id=? AND account_id=? AND trading_day=?))::text
                """,String.class,user,account,day,user,day,user,account,day);
    }
}
