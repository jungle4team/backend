package com.stock.api.order;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = "stock.master.enabled=false")
class TradingHistoryMigrationTest {
    @Autowired JdbcTemplate db;
    private final String schema = "history_test_" + UUID.randomUUID().toString().replace("-", "");

    private Flyway migration(String target) {
        return Flyway.configure().dataSource(db.getDataSource()).schemas(schema).defaultSchema(schema)
                .target(target).load();
    }

    @Test void addsHistoryToExistingAccountsAndRejectsDuplicateOrMockData() {
        db.execute("CREATE SCHEMA " + schema);
        try {
            migration("21").migrate();
            long user = db.queryForObject("INSERT INTO " + schema + ".users DEFAULT VALUES RETURNING id", Long.class);
            String account = "INSERT INTO " + schema + ".broker_accounts(user_id, broker, is_mock, account_ref)"
                    + " VALUES (?, 'KIS', ?, gen_random_uuid()) RETURNING id";
            long live = db.queryForObject(account, Long.class, user, false);
            long mock = db.queryForObject(account, Long.class, user, true);
            var upgrade = migration("25");
            var result = upgrade.migrate();
            assertTrue(result.migrationsExecuted > 0);
            assertEquals("V25__create_trading_history.sql", upgrade.info().current().getScript());
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);

            var insert = "INSERT INTO " + schema + ".trading_history_days"
                    + "(broker_account_id, trading_day, fetched_at, checked_at) VALUES (?, current_date, now(), now()) RETURNING id";
            assertThrows(DataIntegrityViolationException.class, () -> db.queryForObject(insert, Long.class, mock));
            long day = db.queryForObject(insert, Long.class, live);
            assertThrows(DuplicateKeyException.class, () -> db.queryForObject(insert, Long.class, live));
            var cash = migration("26");
            assertEquals(1, cash.migrate().migrationsExecuted);
            assertEquals("V26__account_cash_flows.sql", cash.info().current().getScript());
            cash.validate();
            assertEquals(0, cash.migrate().migrationsExecuted);
            assertEquals(day, db.queryForObject("SELECT id FROM " + schema
                    + ".trading_history_days WHERE broker_account_id=?", Long.class, live));
            assertThrows(DataIntegrityViolationException.class, () -> db.update("""
                    INSERT INTO %s.cash_flow_windows (broker_account_id, previous_trading_date, trading_date,
                        start_exclusive, end_inclusive, expected_entries, checked_at)
                    VALUES (?, current_date - 1, current_date, now() - interval '1 day', now(), 0, now())
                    """.formatted(schema), mock));
            var profit = """
                    INSERT INTO %s.broker_trade_profits (day_id, symbol, trade_type, loan_date, buy_quantity,
                        buy_amount_krw, sell_quantity, sell_amount_krw) VALUES (?, '005930', '현금', ?, 1, 70000, 0, 0)
                    """.formatted(schema);
            db.update(profit, day, null);
            assertThrows(DuplicateKeyException.class, () -> db.update(profit, day, null));
            db.update(profit, day, java.time.LocalDate.of(2026, 1, 5));
            db.update("UPDATE " + schema + ".broker_accounts SET disconnected_at = now() WHERE id = ?", live);
            assertThrows(DataIntegrityViolationException.class, () -> db.queryForObject(insert, Long.class, live));
            assertEquals(2, db.queryForObject("SELECT count(*) FROM " + schema + ".broker_trade_profits", Integer.class));
        } finally {
            db.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}
