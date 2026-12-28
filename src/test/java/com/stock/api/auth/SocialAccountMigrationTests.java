package com.stock.api.auth;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
class SocialAccountMigrationTests {
    @Test void upgradePreservesIdsAndBrokerLinksWithoutInferringConsent(@Autowired DataSource source) {
        var db = new JdbcTemplate(source);
        String schema = "login_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        db.execute("CREATE SCHEMA " + schema);
        try {
            flyway(source, schema, "1").migrate();
            long id = db.queryForObject("INSERT INTO " + schema + ".users(provider,provider_user_id,kis_connected_at)"
                    + " VALUES ('GOOGLE','same-sub',now()) RETURNING id", Long.class);
            db.update("INSERT INTO " + schema + ".users(provider,provider_user_id) VALUES ('OTHER','same-sub')");
            flyway(source, schema, "2").migrate();
            var ref = UUID.randomUUID();
            db.update("INSERT INTO " + schema + ".broker_accounts(user_id,broker,is_mock,account_ref)"
                    + " VALUES (?,'KIS',false,?)", id, ref);
            flyway(source, schema, "latest").migrate();
            assertEquals(2, db.queryForObject("SELECT count(*) FROM " + schema + ".social_accounts", Integer.class));
            assertEquals(id, db.queryForObject("""
                    SELECT u.id FROM %1$s.users u JOIN %1$s.social_accounts s ON s.user_id=u.id
                      JOIN %1$s.broker_accounts a ON a.user_id=u.id
                    WHERE s.provider='GOOGLE' AND s.provider_user_id='same-sub' AND a.account_ref=?
                      AND u.kis_connected_at IS NOT NULL AND u.status='PENDING'
                    """.formatted(schema), Long.class, ref));
            assertEquals(0, db.queryForObject("""
                    SELECT count(*) FROM information_schema.columns WHERE table_schema=? AND table_name='users'
                    AND column_name IN ('provider','provider_user_id')
                    """, Integer.class, schema));
        } finally {
            db.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private Flyway flyway(DataSource source, String schema, String target) {
        return Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).target(target).load();
    }
}
