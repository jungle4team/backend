package com.stock.api.account;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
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
class AssetSnapshotMigrationTest {
    @Autowired JdbcTemplate db;
    private final String schema = "snapshot_test_" + UUID.randomUUID().toString().replace("-", "");
    private final LocalDate day = LocalDate.of(2026, 12, 28);

    private Flyway migration(String target) {
        return Flyway.configure().dataSource(db.getDataSource()).schemas(schema).defaultSchema(schema)
                .target(target).load();
    }

    @Test void upgradePreservesAccountsAndIsolatesDailyPositions() {
        db.execute("CREATE SCHEMA " + schema);
        try {
            var base = migration("20");
            base.migrate();
            assertEquals("V20__execution_fill_amount.sql", base.info().current().getScript());
            long user = db.queryForObject("INSERT INTO " + schema + ".users DEFAULT VALUES RETURNING id", Long.class);
            long live = account(user, false);
            long other = account(user, false);
            long mock = account(user, true);
            long stock = db.queryForObject("""
                    INSERT INTO %s.stocks(market, symbol, isin, name, stock_type)
                    VALUES ('KOSPI', '005930', 'KR7005930003', '삼성전자', 'COMMON') RETURNING id
                    """.formatted(schema), Long.class);

            var upgrade = migration("21");
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            assertEquals("V21__create_asset_snapshots.sql", upgrade.info().current().getScript());
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertThrows(DataIntegrityViolationException.class, () -> snapshot(mock, day));
            long first = snapshot(live, day);
            long next = snapshot(live, day.plusDays(1));
            long otherSnapshot = snapshot(other, day);
            assertThrows(DuplicateKeyException.class, () -> snapshot(live, day));
            assertEquals("PENDING", db.queryForObject("""
                    SELECT status FROM %s.asset_snapshots WHERE id=? AND valuation_at IS NULL
                    AND net_assets_krw IS NULL AND d2_estimated_deposit_krw = -500
                    """.formatted(schema), String.class, first));

            position(first, stock, "005930", 10);
            position(next, stock, "005930", 8);
            position(first, null, "000660", 3);
            position(first, null, "000001", 1);
            assertThrows(DuplicateKeyException.class, () -> position(first, null, "000660", 1));
            assertThrows(DuplicateKeyException.class, () -> position(first, null, "005930", 1));
            assertThrows(DuplicateKeyException.class, () -> position(first, stock, "005930", 1));
            assertThrows(DataIntegrityViolationException.class, () -> position(-1, stock, "005930", 1));
            assertThrows(DataIntegrityViolationException.class, () -> position(otherSnapshot, stock, "000660", 1));
            assertThrows(DataIntegrityViolationException.class, () -> db.update(
                    "UPDATE " + schema + ".asset_snapshot_positions SET quantity=0 WHERE asset_snapshot_id=?", first));
            assertThrows(DataIntegrityViolationException.class, () -> db.update(
                    "UPDATE " + schema + ".asset_snapshots SET valuation_at=fetched_at + interval '1 second' WHERE id=?", first));
            assertEquals(new BigDecimal("70000.12345678"), db.queryForObject("""
                    SELECT average_price_krw FROM %s.asset_snapshot_positions
                    WHERE asset_snapshot_id=? AND stock_id=? AND quantity=10
                    """.formatted(schema), BigDecimal.class, first, stock));

            String change = "UPDATE " + schema + ".asset_snapshots SET status=? WHERE id=?";
            assertThrows(DataIntegrityViolationException.class, () -> db.update(change, "INVALID", first));
            assertThrows(DataIntegrityViolationException.class, () -> db.update(
                    "UPDATE " + schema + ".asset_snapshots SET broker_account_id=? WHERE id=?", mock, first));
            assertEquals(1, db.update(change, "MISMATCH", first));
            assertEquals(1, db.update(change, "CONFIRMED", first));
            db.update("UPDATE " + schema + ".broker_accounts SET disconnected_at=now() WHERE id=?", live);
            assertThrows(DataIntegrityViolationException.class, () -> snapshot(live, day.plusDays(2)));
            assertEquals(2, db.queryForObject("""
                    SELECT count(*) FROM %1$s.asset_snapshots s
                    JOIN %1$s.asset_snapshot_positions p ON p.asset_snapshot_id=s.id
                    WHERE s.broker_account_id=? AND p.stock_id=?
                    """.formatted(schema), Integer.class, live, stock));
        } finally {
            db.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private long account(long user, boolean mock) {
        return db.queryForObject("""
                INSERT INTO %s.broker_accounts(user_id, broker, is_mock, account_ref)
                VALUES (?, 'KIS', ?, ?) RETURNING id
                """.formatted(schema), Long.class, user, mock, UUID.randomUUID());
    }

    private long snapshot(long account, LocalDate date) {
        return db.queryForObject("""
                INSERT INTO %s.asset_snapshots(broker_account_id, trading_date, total_assets_krw, deposit_krw,
                    d2_estimated_deposit_krw, holdings_value_krw, purchase_amount_krw, evaluation_pnl_krw, fetched_at)
                VALUES (?, ?, 689500, 1000, -500, 690000, 700001.2346, -10001.2346, ?) RETURNING id
                """.formatted(schema), Long.class, account, date,
                date.atTime(15, 40).atZone(ZoneId.of("Asia/Seoul")).toOffsetDateTime());
    }

    private void position(long snapshot, Long stock, String symbol, long quantity) {
        db.update("""
                INSERT INTO %s.asset_snapshot_positions(asset_snapshot_id, stock_id, symbol, quantity,
                    average_price_krw, purchase_amount_krw, valuation_price_krw, evaluation_amount_krw, evaluation_pnl_krw)
                VALUES (?, ?, ?, ?, 70000.12345678, 700001.2346, 69000, 690000, -10001.2346)
                """.formatted(schema), snapshot, stock, symbol, quantity);
    }
}
