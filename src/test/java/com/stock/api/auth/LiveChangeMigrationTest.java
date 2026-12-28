package com.stock.api.auth;

import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class LiveChangeMigrationTest {
    @Test void upgradeNeverInfersAnUnknownRevisionsBaseline(@Autowired DataSource source) {
        var db = new JdbcTemplate(source);
        var schema = "change_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var parent = UUID.randomUUID();
        var child = UUID.randomUUID();
        var draft = UUID.randomUUID();
        db.execute("CREATE SCHEMA " + schema);
        try {
            migration(source, schema, "14").migrate();
            new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
                db.execute("SET LOCAL search_path TO " + schema);
                long user = db.queryForObject("INSERT INTO users DEFAULT VALUES RETURNING id", Long.class);
                long account = db.queryForObject("""
                        INSERT INTO broker_accounts(user_id,broker,is_mock,account_ref)
                        VALUES (?, 'KIS', false, ?) RETURNING id
                        """, Long.class, user, UUID.randomUUID());
                db.update("""
                        INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,
                            quantity,limit_price,state,broker_branch,broker_order_no,action_kind,original_id)
                        VALUES (?, ?, ?, ?, '2026-12-28','005930','BUY',10,50000,'OPEN','00012','0000000007','LIMIT',NULL),
                               (?, ?, ?, ?, '2026-12-28','005930','BUY',2,51000,'UNKNOWN','00012','0000000008','REVISE',?),
                               (?, ?, ?, ?, '2026-12-28','005930','BUY',2,51000,'DRAFT',NULL,NULL,'REVISE',?)
                        """, parent, user, account, UUID.randomUUID(), child, user, account, UUID.randomUUID(), parent,
                        draft, user, account, UUID.randomUUID(), parent);
                db.update("""
                        INSERT INTO live_executions(order_id,filled,remaining,canceled,rejected,state)
                        VALUES (?,0,8,2,0,'OPEN')
                        """, parent);
            });

            var upgrade = migration(source, schema, "15");
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertEquals(child, db.queryForObject("""
                    SELECT c.id FROM %1$s.live_orders c
                    JOIN %1$s.live_executions e ON e.order_id=c.original_id
                    WHERE c.original_id=? AND c.state='UNKNOWN' AND c.parent_canceled_before IS NULL
                      AND c.broker_order_no='0000000008' AND e.canceled=2
                    """.formatted(schema), UUID.class, parent));
            String setBaseline = "UPDATE " + schema + ".live_orders SET parent_canceled_before=? WHERE id=?";
            assertThrows(DataIntegrityViolationException.class, () -> db.update(setBaseline, 0L, parent));
            assertThrows(DataIntegrityViolationException.class, () -> db.update(setBaseline, -1L, child));
            assertThrows(DataIntegrityViolationException.class, () -> db.update(setBaseline, Long.MAX_VALUE, child));
            assertThrows(DataIntegrityViolationException.class, () -> db.update(setBaseline, 0L, draft));
            assertEquals(1, db.update(setBaseline, 0L, child));
            assertEquals(0L, db.queryForObject("SELECT parent_canceled_before FROM " + schema
                    + ".live_orders WHERE id=?", Long.class, child));

            var pending = migration(source, schema, "16");
            assertEquals(1, pending.migrate().migrationsExecuted);
            pending.validate();
            assertEquals(0, pending.migrate().migrationsExecuted);
            assertEquals(0, db.queryForObject("SELECT count(*) FROM " + schema + ".live_pending_notices", Integer.class));
            assertEquals(0L, db.queryForObject("SELECT parent_canceled_before FROM " + schema
                    + ".live_orders WHERE id=? AND state='UNKNOWN'", Long.class, child));
        } finally {
            db.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private Flyway migration(DataSource source, String schema, String target) {
        return Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).target(target).load();
    }
}
