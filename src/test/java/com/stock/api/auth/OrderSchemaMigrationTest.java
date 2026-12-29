package com.stock.api.auth;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest
class OrderSchemaMigrationTest {
    @Autowired JdbcTemplate db;

    @Test void upgradePreservesV8OrderAndV9EtfWithoutUnlockingLegacyAccounts() {
        String schema = "live_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var data = db.getDataSource();
        db.execute("CREATE SCHEMA " + schema);
        try {
            Flyway.configure().dataSource(data).schemas(schema).target("8").load().migrate();
            long user = db.queryForObject("INSERT INTO " + schema +
                    ".users(provider,provider_user_id,kis_connected_at) VALUES ('GOOGLE','legacy',now()) RETURNING id",Long.class);
            var accountRef = UUID.randomUUID();
            long account = db.queryForObject("INSERT INTO " + schema +
                    ".broker_accounts(user_id,broker,is_mock,account_ref) VALUES (?,'KIS',false,?) RETURNING id",
                    Long.class,user,accountRef);
            UUID id = UUID.randomUUID();
            // V8 ownership trigger resolves broker_accounts in the application's search_path.
            new TransactionTemplate(new DataSourceTransactionManager(data)).executeWithoutResult(status -> {
                db.execute("SET LOCAL search_path TO " + schema);
                db.update("""
                        INSERT INTO live_orders(id,user_id,account_id,client_order_id,trading_day,symbol,side,quantity,limit_price,state)
                        VALUES (?,?,?,?,'2026-12-28','005930','BUY',1,50000,'DRAFT')
                        """,id,user,account,UUID.randomUUID());
            });
            var etf = Flyway.configure().dataSource(data).schemas(schema).target("9").load();
            assertEquals(1, etf.migrate().migrationsExecuted);
            long stock = db.queryForObject("INSERT INTO " + schema + """
                    .stocks(market, symbol, isin, name, stock_type)
                    VALUES ('KOSPI','069500','KR7069500007','KODEX 200','ETF') RETURNING id
                    """, Long.class);
            db.update("INSERT INTO " + schema + """
                    .etf_profiles(stock_id, isin, listing_name, asset_type, region, strategy, basis, needs_review)
                    VALUES (?, 'KR7069500007','KODEX 200','UNKNOWN','UNKNOWN','UNKNOWN','UNMAPPED',true)
                    """, stock);
            var upgrade = Flyway.configure().dataSource(data).schemas(schema).target("12").load();
            assertEquals(3,upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0,upgrade.migrate().migrationsExecuted);
            assertEquals(stock, db.queryForObject("SELECT stock_id FROM " + schema +
                    ".etf_profiles WHERE isin='KR7069500007' AND needs_review AND basis='UNMAPPED'", Long.class));
            assertEquals(id,db.queryForObject("SELECT id FROM " + schema + """
                    .live_orders WHERE state='DRAFT' AND action_kind='LIMIT' AND estimated_price IS NULL
                    AND projected_weight_percent IS NULL AND limit_price=50000
                    """, UUID.class));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM "+schema+".live_trading_permissions",Integer.class));

            // A linked trading account is not evidence of consent to the new signup terms.
            var signup = Flyway.configure().dataSource(data).schemas(schema).target("14").load();
            assertEquals(2, signup.migrate().migrationsExecuted);
            signup.validate();
            assertEquals(0, signup.migrate().migrationsExecuted);
            assertEquals(id, db.queryForObject("""
                    SELECT o.id FROM %1$s.live_orders o
                    JOIN %1$s.broker_accounts a ON a.id=o.account_id AND a.user_id=o.user_id
                    JOIN %1$s.users u ON u.id=a.user_id
                    JOIN %1$s.social_accounts s ON s.user_id=u.id
                    WHERE u.id=? AND a.id=? AND a.account_ref=? AND a.disconnected_at IS NULL
                      AND u.kis_connected_at IS NOT NULL AND u.status='PENDING'
                      AND s.provider='GOOGLE' AND s.provider_user_id='legacy'
                      AND o.state='DRAFT' AND o.action_kind='LIMIT' AND o.limit_price=50000
                    """.formatted(schema), UUID.class, user, account, accountRef));
            assertEquals(stock, db.queryForObject("""
                    SELECT p.stock_id FROM %1$s.etf_profiles p JOIN %1$s.stocks s ON s.id=p.stock_id
                    WHERE s.symbol='069500' AND p.isin=s.isin AND p.basis='UNMAPPED' AND p.needs_review
                    """.formatted(schema), Long.class));
            for (String table : java.util.List.of("user_profiles", "user_consents", "live_trading_permissions"))
                assertEquals(0, db.queryForObject("SELECT count(*) FROM " + schema + "." + table, Integer.class), table);
        } finally {
            db.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}
