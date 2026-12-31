package com.stock.api.auth;

import com.stock.api.kis.MockKisConfig;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("local")
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
@Transactional
class AssetSnapshotApiTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired MockKisConfig.Stub kis;
    private long owner, account;
    private MockHttpSession member;
    private String base;

    @BeforeEach void setup() {
        kis.reset();
        owner = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        member = session(owner, true);
        account = newAccount(false);
        base = path(account);
    }

    @AfterEach void noBrokerCalls() {
        assertTrue(kis.requests.isEmpty());
    }

    private MockHttpSession session(long id, boolean consented) {
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(id, consented));
        return session;
    }

    private String path(long id) {
        return "/api/accounts/" + id + "/asset-snapshots";
    }

    private long newAccount(boolean mock) {
        long id = db.queryForObject("""
                INSERT INTO broker_accounts(user_id, broker, is_mock, account_ref)
                VALUES (?, 'KIS', ?, ?) RETURNING id
                """, Long.class, owner, mock, UUID.randomUUID());
        db.update("""
                INSERT INTO broker_account_credentials(broker_account_id, account_fingerprint, key_version, nonce, ciphertext)
                VALUES (?, ?, 1, ?, ?)
                """, id, java.nio.ByteBuffer.allocate(32).putLong(id).array(),
                java.nio.ByteBuffer.allocate(12).putLong(id).array(), new byte[32]);
        return id;
    }

    private long snapshot(long id, String day, int total, String status) {
        return db.queryForObject("""
                INSERT INTO asset_snapshots(broker_account_id, trading_date, total_assets_krw, deposit_krw,
                    d2_estimated_deposit_krw, holdings_value_krw, purchase_amount_krw, evaluation_pnl_krw,
                    fetched_at, status)
                VALUES (?, ?, ?, 10, -5, 90, 95, -5, ?, ?) RETURNING id
                """, Long.class, id, LocalDate.parse(day), total,
                LocalDate.parse(day).atTime(15, 35).atZone(ZoneId.of("Asia/Seoul")).toOffsetDateTime(), status);
    }

    @Test void listsOnlyStoredDaysInOrderForOneAccountAndIncludesBothEnds() throws Exception {
        snapshot(account, "2024-12-31", 110, "MISMATCH");
        snapshot(account, "2024-01-01", 100, "CONFIRMED");
        snapshot(account, "2023-12-29", 80, "PENDING");
        snapshot(newAccount(false), "2024-01-01", 999, "CONFIRMED");
        mvc.perform(get(base + "?from=2024-01-01&to=2024-12-31").session(member))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.accountId").value(account))
                .andExpect(jsonPath("$.data.environment").value("REAL"))
                .andExpect(jsonPath("$.data.from").value("2024-01-01"))
                .andExpect(jsonPath("$.data.to").value("2024-12-31"))
                .andExpect(jsonPath("$.data.snapshots.length()").value(2))
                .andExpect(jsonPath("$.data.snapshots[0].tradingDate").value("2024-01-01"))
                .andExpect(jsonPath("$.data.snapshots[0].totalAssetsKrw").value(100))
                .andExpect(jsonPath("$.data.snapshots[0].positions").doesNotExist())
                .andExpect(jsonPath("$.data.snapshots[1].status").value("MISMATCH"))
                .andExpect(jsonPath("$.data.snapshots[1].totalAssetsKrw").value(110));
    }

    @Test void returnsStoredAmountsAndUnmappedPositionsWithoutMixingDaysOrAccounts() throws Exception {
        long id = snapshot(account, "2024-01-02", 100, "MISMATCH");
        long other = snapshot(newAccount(false), "2024-01-02", 200, "CONFIRMED");
        long prior = snapshot(account, "2024-01-01", 80, "CONFIRMED");
        db.update("""
                INSERT INTO asset_snapshot_positions(asset_snapshot_id, symbol, quantity, average_price_krw,
                    purchase_amount_krw, valuation_price_krw, evaluation_amount_krw, evaluation_pnl_krw)
                VALUES (?, 'ZZ9T02', 1, 45, 45, 45, 45, 0), (?, 'ZZ9T01', 2, 25.125, 50.25, 22.5, 45, -5.25),
                       (?, 'OTHER1', 1, 20, 20, 20, 20, 0), (?, 'PRIOR1', 1, 10, 10, 10, 10, 0)
                """, id, id, other, prior);
        mvc.perform(get(base + "/2024-01-02").session(member))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.summary.tradingDate").value("2024-01-02"))
                .andExpect(jsonPath("$.data.summary.status").value("MISMATCH"))
                .andExpect(jsonPath("$.data.summary.totalAssetsKrw").value(100))
                .andExpect(jsonPath("$.data.summary.netAssetsKrw").value(nullValue()))
                .andExpect(jsonPath("$.data.summary.d2EstimatedDepositKrw").value(-5))
                .andExpect(jsonPath("$.data.summary.totalPurchaseAmountKrw").value(95))
                .andExpect(jsonPath("$.data.summary.fetchedAt").value("2024-01-02T06:35:00Z"))
                .andExpect(jsonPath("$.data.summary.valuationAt").value(nullValue()))
                .andExpect(jsonPath("$.data.positions.length()").value(2))
                .andExpect(jsonPath("$.data.positions[0].stockId").value(nullValue()))
                .andExpect(jsonPath("$.data.positions[0].symbol").value("ZZ9T01"))
                .andExpect(jsonPath("$.data.positions[0].quantity").value(2))
                .andExpect(jsonPath("$.data.positions[0].averagePriceKrw").value(25.125))
                .andExpect(jsonPath("$.data.positions[0].evaluationPnlKrw").value(-5.25));
    }

    @Test void keepsLinkedPositionAfterDelistingAndDistinguishesZeroFromMissing() throws Exception {
        long id = snapshot(account, "2024-01-02", 100, "CONFIRMED");
        db.update("UPDATE asset_snapshots SET net_assets_krw=0, valuation_at=fetched_at - interval '5 minutes' WHERE id=?", id);
        long stock = db.queryForObject("""
                INSERT INTO stocks(market, symbol, isin, name, stock_type)
                VALUES ('KOSPI', 'ZZ9T03', 'KR7000000003', 'snapshot', 'COMMON') RETURNING id
                """, Long.class);
        db.update("""
                INSERT INTO asset_snapshot_positions(asset_snapshot_id, stock_id, symbol, quantity, average_price_krw,
                    purchase_amount_krw, valuation_price_krw, evaluation_amount_krw, evaluation_pnl_krw)
                VALUES (?, ?, 'ZZ9T03', 1, 95, 95, 90, 90, -5)
                """, id, stock);
        db.update("UPDATE stocks SET is_active=false WHERE id=?", stock);
        mvc.perform(get(base + "/2024-01-02").session(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary.valuationAt").value("2024-01-02T06:30:00Z"))
                .andExpect(jsonPath("$.data.summary.netAssetsKrw").value(0))
                .andExpect(jsonPath("$.data.positions[0].stockId").value(stock))
                .andExpect(jsonPath("$.data.positions[0].symbol").value("ZZ9T03"));
    }

    @Test void distinguishesNoSnapshotFromNoPositions() throws Exception {
        String day = "2024-01-02";
        mvc.perform(get(base + "?from=" + day + "&to=" + day).session(member))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.snapshots").isEmpty());
        mvc.perform(get(base + "/" + day).session(member)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        snapshot(account, day, 100, "PENDING");
        mvc.perform(get(base + "/" + day).session(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary.status").value("PENDING"))
                .andExpect(jsonPath("$.data.positions").isArray()).andExpect(jsonPath("$.data.positions").isEmpty());
    }

    @Test void rejectsInvalidDatesAndRanges() throws Exception {
        var tomorrow = LocalDate.now(ZoneId.of("Asia/Seoul")).plusDays(1);
        for (String suffix : List.of("", "?from=2024-01-01", "?from=2024-01-02&to=2024-01-01",
                "?from=2024-01-01&to=2025-01-01", "?from=2024-02-30&to=2024-03-01",
                "?from=" + tomorrow + "&to=" + tomorrow, "/2024-02-30", "/" + tomorrow)) {
            mvc.perform(get(base + suffix).session(member)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
    }

    @Test void requiresConsentAndActivePersonalAccountOnBothRoutes() throws Exception {
        snapshot(account, "2024-01-02", 100, "CONFIRMED");
        long mock = newAccount(true);
        long unlinked = newAccount(false);
        long noCredentials = newAccount(false);
        db.update("DELETE FROM broker_account_credentials WHERE broker_account_id=?", noCredentials);
        db.update("UPDATE broker_accounts SET disconnected_at=now() WHERE id=?", unlinked);
        for (String suffix : List.of("?from=2024-01-02&to=2024-01-02", "/2024-01-02")) {
            mvc.perform(get(base + suffix)).andExpect(status().isUnauthorized());
            mvc.perform(get(base + suffix).session(session(owner, false))).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));
            mvc.perform(get(base + suffix).session(session(owner + 1, true)).param("userId", "" + owner))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
            for (long id : List.of(mock, unlinked, noCredentials, -1L)) {
                mvc.perform(get(path(id) + suffix).session(member)).andExpect(status().isNotFound());
            }
        }
    }
}
