package com.stock.api.analysis;

import com.stock.api.analysis.BuyReasonService.Content;
import com.stock.api.order.application.PurchaseReader.Personal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("local")
class BuyReasonConcurrencyTest {
    private final String schema = "reason_test_" + UUID.randomUUID().toString().replace("-", "");
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    @Autowired BuyReasonService reasons;

    private <T> T inSchema(Supplier<T> work) {
        return tx.execute(status -> {
            db.execute("SET LOCAL search_path TO " + schema);
            return work.get();
        });
    }

    @Test void migrationPreservesExistingOrdersAndOnlyOneWriterCanAdvanceAVersion() throws Exception {
        var config = Flyway.configure().dataSource(db.getDataSource()).schemas(schema).defaultSchema(schema);
        try {
            config.target("21").load().migrate();
            UUID order = UUID.randomUUID();
            var owner = inSchema(() -> {
                long user = db.queryForObject("INSERT INTO users DEFAULT VALUES RETURNING id", Long.class);
                long account = db.queryForObject("""
                        INSERT INTO broker_accounts(user_id,broker,is_mock,account_ref)
                        VALUES (?,'KIS',false,gen_random_uuid()) RETURNING id
                        """, Long.class, user);
                db.update("""
                        INSERT INTO broker_account_credentials(broker_account_id,account_fingerprint,key_version,nonce,ciphertext)
                        VALUES (?,decode(repeat('ab',32),'hex'),1,decode(repeat('cd',12),'hex'),decode(repeat('ef',17),'hex'))
                        """, account);
                db.update("""
                        INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,quantity,
                            limit_price,state,broker_branch,broker_order_no)
                        VALUES (?,?,?,gen_random_uuid(),'2026-12-28','005930','BUY',5,70000,'CANCELED','00001','0000000001')
                        """, order, user, account);
                db.update("""
                        INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state)
                        VALUES (?,2,0,3,0,'CANCELED')
                        """, order);
                return new Personal(user, account);
            });
            var upgrade = config.target("24").load();
            upgrade.migrate();
            assertEquals("V24__create_trade_reasons.sql", upgrade.info().current().getScript());
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertThrows(DataIntegrityViolationException.class, () -> inSchema(() ->
                    db.update("INSERT INTO trade_reasons VALUES (gen_random_uuid(),gen_random_uuid())")));
            var initial = new Content(null, List.of("배당"), null);
            race(() -> reasons.create(owner, order, initial));
            UUID id = inSchema(() -> reasons.detail(owner, order).reason().reasonId());
            assertThrows(DataIntegrityViolationException.class, () -> inSchema(() ->
                    db.update("INSERT INTO trade_reason_versions(reason_id,version) VALUES (?,2)", id)));
            race(() -> reasons.replace(owner, id, 1, new Content(null, List.of(), "변경")));
            var page = inSchema(() -> reasons.versions(owner, id, null));
            assertEquals(2, page.items().size());
            assertEquals(2, page.items().getFirst().version());
            assertEquals(List.of("배당"), page.items().getLast().tags());
        } finally {
            db.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private void race(Supplier<BuyReasonService.BuyReason> write) throws Exception {
        var start = new CyclicBarrier(2);
        Callable<Integer> attempt = () -> {
            start.await(5, TimeUnit.SECONDS);
            try {
                inSchema(write);
                return 200;
            } catch (ResponseStatusException e) {
                return e.getStatusCode().value();
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(attempt);
            var b = pool.submit(attempt);
            assertEquals(List.of(200,409), List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS))
                    .stream().sorted().toList());
        }
    }
}
