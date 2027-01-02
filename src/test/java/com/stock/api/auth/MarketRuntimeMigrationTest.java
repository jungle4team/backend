package com.stock.api.auth;

import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class MarketRuntimeMigrationTest {
    @Test void upgradesFromV23WithoutRecreatingAccountsOrGrantingAccess(@Autowired DataSource source) {
        var db = new JdbcTemplate(source);
        var schema = "runtime_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        db.execute("CREATE SCHEMA " + schema);
        try {
            var config = Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema);
            assertEquals(23, config.target("23").load().migrate().migrationsExecuted);
            var user = db.queryForObject("INSERT INTO " + schema + ".users DEFAULT VALUES RETURNING id", Long.class);
            var ref = UUID.randomUUID();
            var account = db.queryForObject("INSERT INTO " + schema + """
                    .broker_accounts(user_id,broker,is_mock,account_ref)
                    VALUES (?, 'KIS', false, ?) RETURNING id
                    """, Long.class, user, ref);

            var team = config.target("29").load();
            assertEquals(6, team.migrate().migrationsExecuted);
            team.validate();
            assertEquals(0, team.migrate().migrationsExecuted);
            var upgrade = config.target("35").load();
            assertEquals(6, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            var watches=config.target("36").load();
            assertEquals(1,watches.migrate().migrationsExecuted);
            watches.validate();
            assertEquals(0,watches.migrate().migrationsExecuted);
            assertEquals(0,db.queryForObject("SELECT count(*) FROM "+schema+".member_market_watches",Integer.class));
            assertEquals(ref, db.queryForObject("SELECT account_ref FROM " + schema
                    + ".broker_accounts WHERE id=? AND user_id=?", UUID.class, account, user));
            assertEquals(6, db.queryForObject("SELECT count(*) FROM " + schema
                    + ".flyway_schema_history WHERE success AND version::int BETWEEN 30 AND 35", Integer.class));
            assertNull(db.queryForObject("SELECT to_regclass(?)::text", String.class, schema+".kiwoom_batches"));
            for (String table : new String[]{"live_trading_permissions", "live_reconciliation_leases", "live_permission_audit"}) {
                assertEquals(0, db.queryForObject("SELECT count(*) FROM " + schema + "." + table, Integer.class));
            }
        } finally {
            db.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}
