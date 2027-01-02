package com.stock.api.auth;

import com.stock.api.account.CashFlowLedger;
import com.stock.api.account.CashFlowLedger.Direction;
import com.stock.api.account.CashFlowLedger.Entry;
import com.stock.api.kis.MockKisConfig;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.*;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("local")
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
@Transactional
class PerformanceReportApiTest {
    private static final LocalDate MON = LocalDate.of(2026, 12, 28);
    private static final LocalDate TUE = MON.plusDays(1);
    private static final LocalDate WED = MON.plusDays(2);
    private static final String PATH = "/api/accounts/{id}/performance-reports";
    private static final String LIMIT = "/api/accounts/{id}/loss-limit";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired CashFlowLedger ledger;
    @Autowired MockKisConfig.Stub kis;
    private long user, account;

    @BeforeEach void setUp() {
        kis.reset();
        user = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        account = newAccount(false);
    }

    @AfterEach void noBrokerCalls() {
        assertTrue(kis.requests.isEmpty());
    }

    private long newAccount(boolean mock) {
        long id = db.queryForObject("""
                INSERT INTO broker_accounts(user_id, broker, is_mock, account_ref, created_at)
                VALUES (?, 'KIS', ?, gen_random_uuid(), ?) RETURNING id
                """, Long.class, user, mock, close(MON).atOffset(ZoneOffset.UTC));
        db.update("""
                INSERT INTO broker_account_credentials(broker_account_id, account_fingerprint, key_version, nonce, ciphertext)
                VALUES (?, ?, 1, ?, ?)
                """, id, ByteBuffer.allocate(32).putLong(id).array(), ByteBuffer.allocate(12).putLong(id).array(), new byte[32]);
        return id;
    }

    private MockHttpSession session(long owner, boolean consented) {
        var session = new MockHttpSession();
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, consented));
        return session;
    }

    private ResultActions changeLimit(long id, String body) throws Exception {
        var session = session(user, true);
        var csrf = ((AccountSession) session.getAttribute(AccountSession.ATTRIBUTE)).csrfToken();
        return mvc.perform(put(LIMIT, id).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(body));
    }

    @Test void restrictsLossLimitsToConsentedActiveOwnerWithCsrf() throws Exception {
        var body = "{\"limitKrw\":100000,\"expectedVersion\":0}";
        mvc.perform(get(LIMIT, account)).andExpect(status().isUnauthorized());
        mvc.perform(get(LIMIT, account).session(session(user, false))).andExpect(status().isForbidden());
        mvc.perform(get(LIMIT + "/history", account).session(session(user + 1000, true)))
                .andExpect(status().isNotFound());
        mvc.perform(put(LIMIT, account).session(session(user, true)).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        changeLimit(newAccount(true), body).andExpect(status().isNotFound());
        db.update("UPDATE broker_accounts SET disconnected_at = now() WHERE id = ?", account);
        changeLimit(account, body).andExpect(status().isNotFound());
        mvc.perform(get(LIMIT, account).session(session(user, true))).andExpect(status().isNotFound());
    }

    @Test void settingsValidateWholeWonAndNeverWriteToTradingPermissions() throws Exception {
        mvc.perform(get(LIMIT, account).session(session(user, true)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.latestVersion").value(0))
                .andExpect(jsonPath("$.data.current").value(nullValue()))
                .andExpect(jsonPath("$.data.today").value(nullValue()));
        for (String amount : List.of("0", "-1", "0.5", "null", "9223372036854775808"))
            changeLimit(account, "{\"limitKrw\":" + amount + ",\"expectedVersion\":0}")
                    .andExpect(status().isBadRequest());
        changeLimit(account, "{\"limitKrw\":100000}").andExpect(status().isBadRequest());
        changeLimit(account, "{\"limitKrw\":100000,\"expectedVersion\":0}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.current.limitKrw").value(100000))
                .andExpect(jsonPath("$.data.latestVersion").value(1));
        changeLimit(account, "{\"limitKrw\":50000,\"expectedVersion\":0}")
                .andExpect(status().isConflict());
        changeLimit(account, "{\"limitKrw\":150000,\"expectedVersion\":1}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.current.limitKrw").value(100000))
                .andExpect(jsonPath("$.data.scheduled.limitKrw").value(150000))
                .andExpect(jsonPath("$.data.latestVersion").value(2));
        changeLimit(account, "{\"limitKrw\":150000,\"expectedVersion\":2}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.latestVersion").value(2));
        changeLimit(account, "{\"limitKrw\":50000,\"expectedVersion\":2}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.scheduled").value(nullValue()))
                .andExpect(jsonPath("$.data.current.limitKrw").value(50000));
        Assertions.assertEquals(0, db.queryForObject("SELECT count(*) FROM live_buy_limits WHERE user_id = ?",
                Integer.class, user));
    }

    @Test void paginatesAllRequestedVersionsIncludingSupersededOnes() throws Exception {
        for (int i = 0; i < 12; i++)
            changeLimit(account, "{\"limitKrw\":" + (100 - i) + ",\"expectedVersion\":" + i + "}")
                    .andExpect(status().isOk());
        var other = newAccount(false);
        changeLimit(other, "{\"limitKrw\":9999,\"expectedVersion\":0}").andExpect(status().isOk());
        mvc.perform(get(LIMIT + "/history", account).session(session(user, true)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(10))
                .andExpect(jsonPath("$.data.items[0].version").value(12))
                .andExpect(jsonPath("$.data.nextBeforeVersion").value(3));
        mvc.perform(get(LIMIT + "/history", account).session(session(user, true)).param("beforeVersion", "3"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.items[1].limitKrw").value(100))
                .andExpect(jsonPath("$.data.nextBeforeVersion").value(nullValue()));
        mvc.perform(get(LIMIT + "/history", account).session(session(user, true)).param("beforeVersion", "0"))
                .andExpect(status().isBadRequest());
    }

    @Test void reportPreservesObservedPeaksAndDoesNotApplyCurrentSettingsToMissingDays() throws Exception {
        var at = close(TUE).atOffset(ZoneOffset.UTC);
        db.update("""
                INSERT INTO loss_limit_policies VALUES (?, 1, 100000, ?, ?), (?, 2, 50000, ?, ?)
                """, account, at.minusHours(5), at.minusHours(5), account, at.minusHours(2), at.minusHours(2));
        db.update("""
                INSERT INTO loss_limit_observations VALUES
                (?, 1, ?, 90000, 'ORDER_GROSS_LOSS_V1'), (?, 2, ?, 55000, 'ORDER_GROSS_LOSS_V1'),
                (?, 2, ?, 30000, 'ORDER_GROSS_LOSS_V1'), (?, 2, ?, 40000, 'ORDER_GROSS_LOSS_V1')
                """, account, at.minusHours(3), account, at.minusHours(1), account, at,
                account, WED.atStartOfDay(ZoneId.of("Asia/Seoul")).toOffsetDateTime());
        report(MON, WED).andExpect(jsonPath("$.data.lossLimits.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.lossLimits.observedDays").value(2))
                .andExpect(jsonPath("$.data.lossLimits.missingDates[0]").value(MON.toString()))
                .andExpect(jsonPath("$.data.lossLimits.nearDays").value(1))
                .andExpect(jsonPath("$.data.lossLimits.nearDates[0]").value(WED.toString()))
                .andExpect(jsonPath("$.data.lossLimits.reachedDays").value(1))
                .andExpect(jsonPath("$.data.lossLimits.reachedDates[0]").value(TUE.toString()))
                .andExpect(jsonPath("$.data.daily[0].lossLimit").value(nullValue()))
                .andExpect(jsonPath("$.data.daily[1].lossLimit.observationCount").value(3))
                .andExpect(jsonPath("$.data.daily[1].lossLimit.peak.policyVersion").value(2))
                .andExpect(jsonPath("$.data.daily[1].lossLimit.peak.usagePct").value(110.0))
                .andExpect(jsonPath("$.data.daily[1].lossLimit.peak.remainingKrw").value(0))
                .andExpect(jsonPath("$.data.daily[1].lossLimit.latest.level").value("NORMAL"))
                .andExpect(jsonPath("$.data.daily[2].lossLimit.peak.level").value("NEAR"))
                .andExpect(jsonPath("$.data.limits.status").value("NO_RECORDS"));
        report(MON, MON).andExpect(jsonPath("$.data.lossLimits.status").value("NO_OBSERVATIONS"))
                .andExpect(jsonPath("$.data.lossLimits.reachedDays").value(nullValue()));
    }

    private ResultActions report(LocalDate from, LocalDate to) throws Exception {
        return mvc.perform(get(PATH, account).session(session(user, true))
                        .param("from", from.toString()).param("to", to.toString()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.accountId").value(account))
                .andExpect(jsonPath("$.data.environment").value("REAL"));
    }

    private static Instant close(LocalDate day) {
        return day.atTime(15, 35).atZone(ZoneId.of("Asia/Seoul")).toInstant();
    }

    private void snapshot(LocalDate day, long assets, String status) {
        db.update("""
                INSERT INTO asset_snapshots(broker_account_id, trading_date, total_assets_krw, deposit_krw,
                    d2_estimated_deposit_krw, holdings_value_krw, purchase_amount_krw, evaluation_pnl_krw, fetched_at, status)
                VALUES (?, ?, ?, ?, ?, 0, 0, 0, ?, ?)
                """, account, day, assets, assets, assets, close(day).atOffset(ZoneOffset.UTC), status);
    }

    private void flow(LocalDate day, Entry... entries) {
        var previous = day.minusDays(1);
        ledger.save(new KisAccountResolver.Binding(user, account), new CashFlowLedger.Statement(previous, day,
                close(previous), close(day), close(day).plusSeconds(10), entries.length, List.of(entries)));
    }

    private long revision(long id, LocalDate day, boolean current) {
        return db.queryForObject("""
                INSERT INTO trading_history_days(broker_account_id, trading_day, fetched_at, checked_at, is_current)
                VALUES (?, ?, now(), now(), ?) RETURNING id
                """, Long.class, id, day, current);
    }

    private void sale(long revision, String symbol, long price, long proceeds, Long profit, Long fee, Long tax) {
        db.update("""
                INSERT INTO broker_trade_profits(day_id, symbol, trade_type, purchase_price_krw, buy_quantity,
                    buy_amount_krw, sell_quantity, sell_amount_krw, realized_profit_krw, fee_krw, tax_krw)
                VALUES (?, ?, '현금', ?, 0, 0, 2, ?, ?, ?, ?)
                """, revision, symbol, price, proceeds, profit, fee, tax);
    }

    private void receipt(long revision, String no, String symbol, long proceeds) {
        db.update("""
                INSERT INTO broker_order_history(day_id, branch, order_no, ordered_at, symbol, side, status,
                    order_price_krw, quantity, filled_quantity, remaining_quantity, cancelled_quantity,
                    rejected_quantity, filled_amount_krw)
                VALUES (?, '', ?, now(), ?, 'SELL', 'CANCELLED', ?, 3, 1, 0, 2, 0, ?)
                """, revision, no, symbol, proceeds, proceeds);
    }

    private void deniedHistory(LocalDate from, LocalDate to) throws Exception {
        mvc.perform(get(PATH, account).session(session(user, true))
                        .param("from", from.toString()).param("to", to.toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("HISTORY_CONSENT_REQUIRED"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test void existingSalesCannotBypassTheConsentWindowOrLeakThroughMixedPeriods() throws Exception {
        // The same UTC instant falls on Wednesday in Korea.
        db.update("UPDATE broker_accounts SET created_at='2026-12-29 15:00:00+00' WHERE id=?", account);
        sale(revision(account, TUE, true), "005930", 50, 120, 20L, 0L, 0L);
        sale(revision(account, WED, true), "000660", 50, 150, 50L, 0L, 0L);
        db.update("UPDATE broker_accounts SET history_consent_at=now() WHERE id=?", newAccount(false));
        deniedHistory(TUE, TUE);
        deniedHistory(TUE, WED);
        report(WED, WED).andExpect(jsonPath("$.data.realized.netProfitKrw").value(50))
                .andExpect(jsonPath("$.data.bySymbol.length()").value(1));
        db.update("UPDATE broker_accounts SET history_consent_at=created_at WHERE id=?", account);
        report(TUE, WED).andExpect(jsonPath("$.data.realized.netProfitKrw").value(70))
                .andExpect(jsonPath("$.data.sales.length()").value(2));
    }

    @Test void consentStartsExactlyOneCalendarYearBeforeTheKoreanDecisionDate() throws Exception {
        db.update("UPDATE broker_accounts SET history_consent_at=created_at WHERE id=?", account);
        var first = MON.minusYears(1);
        sale(revision(account, first.minusDays(1), true), "005930", 50, 120, 20L, 0L, 0L);
        sale(revision(account, first, true), "005930", 50, 130, 30L, 0L, 0L);
        deniedHistory(first.minusDays(1), first);
        report(first, first).andExpect(jsonPath("$.data.realized.netProfitKrw").value(30));
    }

    @Test void verifiesGrossAndNetOnceAndRanksEvenWhenAllPositionsAreClosed() throws Exception {
        sale(revision(account, TUE, false), "005930", 50, 900, 800L, 0L, 0L);
        sale(revision(newAccount(false), TUE, true), "000660", 50, 900, 800L, 0L, 0L);
        long tuesday = revision(account, TUE, true);
        sale(tuesday, "005930", 50_000, 112_000, 10_000L, 500L, 1500L);
        receipt(tuesday, "001", "005930", 55_000);
        receipt(tuesday, "002", "005930", 57_000);
        long wednesday = revision(account, WED, true);
        sale(wednesday, "000660", 25_000, 47_000, -3_000L, 400L, 600L);
        sale(wednesday, "005930", 25_000, 52_000, 2_000L, 0L, 0L);
        snapshot(MON, 100_000, "CONFIRMED");
        snapshot(TUE, 110_000, "CONFIRMED");
        snapshot(WED, 108_000, "CONFIRMED");
        flow(TUE);
        flow(WED);
        report(TUE, WED)
                .andExpect(jsonPath("$.data.realized.costBasisKrw").value(200000))
                .andExpect(jsonPath("$.data.realized.netProfitKrw").value(8000))
                .andExpect(jsonPath("$.data.realized.returnPct").value(4.0))
                .andExpect(jsonPath("$.data.realized.saleRowCount").value(3))
                .andExpect(jsonPath("$.data.sales[0].costCheck").value("REPORTED_NET"))
                .andExpect(jsonPath("$.data.sales[1].costCheck").value("REPORTED_GROSS"))
                .andExpect(jsonPath("$.data.sales[2].costCheck").value("ZERO_COST"))
                .andExpect(jsonPath("$.data.bySymbol[0].symbol").value("005930"))
                .andExpect(jsonPath("$.data.bySymbol[0].rank").value(1))
                .andExpect(jsonPath("$.data.bySymbol[0].realized.netProfitKrw").value(12000))
                .andExpect(jsonPath("$.data.bySymbol[0].contributionPp").value(6.0))
                .andExpect(jsonPath("$.data.bySymbol[1].contributionPp").value(-2.0))
                .andExpect(jsonPath("$.data.accountPerformance.openingAssetsKrw").value(100000))
                .andExpect(jsonPath("$.data.accountPerformance.profitKrw").value(8000))
                .andExpect(jsonPath("$.data.accountPerformance.returnPct").value(8.0))
                .andExpect(jsonPath("$.data.daily[0].balance.performance.returnPct").value(10.0))
                .andExpect(jsonPath("$.data.daily[1].balance.performance.returnPct").value(-1.818182));
    }

    @Test void separatesDepositsFromProfitAndDoesNotCancelOppositeTransfersForReturns() throws Exception {
        snapshot(MON, 10_000_000, "CONFIRMED");
        snapshot(TUE, 12_000_000, "CONFIRMED");
        snapshot(WED, 12_500_000, "CONFIRMED");
        flow(TUE, new Entry("in", close(TUE), Direction.DEPOSIT, BigDecimal.valueOf(2_000_000)));
        flow(WED, new Entry("in2", close(TUE).plusSeconds(10), Direction.DEPOSIT, BigDecimal.TEN),
                new Entry("out", close(WED), Direction.WITHDRAWAL, BigDecimal.TEN));
        report(TUE, WED)
                .andExpect(jsonPath("$.data.accountPerformance.profitKrw").value(500000))
                .andExpect(jsonPath("$.data.accountPerformance.netFlowKrw").value(2000000))
                .andExpect(jsonPath("$.data.accountPerformance.returnPct").value(nullValue()))
                .andExpect(jsonPath("$.data.accountPerformance.issues").value(hasItem("FLOW_VALUATION_MISSING")))
                .andExpect(jsonPath("$.data.daily[0].balance.performance.profitKrw").value(0))
                .andExpect(jsonPath("$.data.daily[1].balance.performance.returnPct").value(nullValue()))
                .andExpect(jsonPath("$.data.realized.issues").value(hasItem("HISTORY_MISSING")));
    }

    @Test void usesUserPolicyAtEachDateAndNeverConvertsBuyBudgetToLossLimit() throws Exception {
        long other = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        db.update("""
                INSERT INTO live_buy_limits(user_id, trading_day, per_order, daily_amount, daily_orders, loss_limit_reached)
                VALUES (?, ?, 20000, 40000, 5, false), (?, ?, 30000, 60000, 8, true), (?, ?, 1, 2, 1, true)
                """, user, MON, user, WED, other, TUE);
        report(MON, WED)
                .andExpect(jsonPath("$.data.limits.status").value("FLAG_ONLY"))
                .andExpect(jsonPath("$.data.limits.recordedDays").value(2))
                .andExpect(jsonPath("$.data.limits.missingDays").value(1))
                .andExpect(jsonPath("$.data.limits.flaggedDays").value(1))
                .andExpect(jsonPath("$.data.daily[0].userBuyLimit.lossLimitReached").value(false))
                .andExpect(jsonPath("$.data.daily[1].userBuyLimit").value(nullValue()))
                .andExpect(jsonPath("$.data.daily[2].userBuyLimit.dailyAmountKrw").value(60000))
                .andExpect(jsonPath("$.data.daily[2].userBuyLimit.lossLimitReached").value(true));
    }

    @Test void emptyCollectedDaysDifferFromMissingDatesAndClosedMarkets() throws Exception {
        revision(account, WED, true);
        report(WED, WED.plusDays(1))
                .andExpect(jsonPath("$.data.daily.length()").value(1))
                .andExpect(jsonPath("$.data.realized.netProfitKrw").value(0))
                .andExpect(jsonPath("$.data.realized.returnPct").value(nullValue()))
                .andExpect(jsonPath("$.data.realized.issues").value(hasItem("NO_SALES")))
                .andExpect(jsonPath("$.data.limits.status").value("NO_RECORDS"))
                .andExpect(jsonPath("$.data.limits.flaggedDays").value(nullValue()));
        report(TUE, WED)
                .andExpect(jsonPath("$.data.realized.netProfitKrw").value(nullValue()))
                .andExpect(jsonPath("$.data.realized.issues").value(hasItem("HISTORY_MISSING")))
                .andExpect(jsonPath("$.data.accountPerformance.issues").value(hasItem("SNAPSHOT_MISSING")));
    }

    @Test void neverRanksPartialResultsOrCountsUnverifiedSalesAsZero() throws Exception {
        long id = revision(account, TUE, true);
        sale(id, "005930", 50, 125, 25L, 1L, 2L);
        sale(id, "000660", 50, 110, 10L, null, 1L);
        report(TUE, TUE)
                .andExpect(jsonPath("$.data.realized.netProfitKrw").value(nullValue()))
                .andExpect(jsonPath("$.data.realized.issues").value(hasItem("COSTS_MISSING")))
                .andExpect(jsonPath("$.data.bySymbol[0].realized.netProfitKrw").value(22))
                .andExpect(jsonPath("$.data.bySymbol[0].contributionPp").value(nullValue()))
                .andExpect(jsonPath("$.data.bySymbol[0].rank").value(nullValue()))
                .andExpect(jsonPath("$.data.sales[0].reportedProfitKrw").value(10));
        receipt(id, "123", "005930", 125);
        report(TUE, TUE).andExpect(jsonPath("$.data.realized.issues").value(hasItem("ORDER_MISMATCH")));
    }

    @Test void blocksUnverifiedBalancesButKeepsVerifiedTrades() throws Exception {
        sale(revision(account, TUE, true), "005930", 50, 120, 20L, 0L, 0L);
        snapshot(MON, 100, "CONFIRMED");
        snapshot(TUE, 120, "CONFIRMED");
        report(TUE, TUE).andExpect(jsonPath("$.data.realized.returnPct").value(20))
                .andExpect(jsonPath("$.data.accountPerformance.issues").value(hasItem("CASH_FLOW_UNVERIFIED")))
                .andExpect(jsonPath("$.data.accountPerformance.profitKrw").value(nullValue()));
        flow(TUE);
        db.update("UPDATE asset_snapshots SET status='MISMATCH' WHERE broker_account_id=? AND trading_date=?",
                account, MON);
        report(TUE, TUE).andExpect(jsonPath("$.data.accountPerformance.issues").value(hasItem("SNAPSHOT_UNCONFIRMED")))
                .andExpect(jsonPath("$.data.accountPerformance.returnPct").value(nullValue()));
    }

    @Test void leavesTheWholePeriodOpenWhenOneTradingDayIsUncollected() throws Exception {
        sale(revision(account, TUE, true), "005930", 50, 120, 20L, 0L, 0L);
        report(TUE, WED).andExpect(jsonPath("$.data.realized.issues").value(hasItem("HISTORY_MISSING")))
                .andExpect(jsonPath("$.data.bySymbol[0].realized.returnPct").value(nullValue()))
                .andExpect(jsonPath("$.data.bySymbol[0].rank").value(nullValue()))
                .andExpect(jsonPath("$.data.daily[0].realized.returnPct").value(20))
                .andExpect(jsonPath("$.data.sales[0].netProfitKrw").value(20));
    }

    @Test void distinguishesMissingOpeningDaySnapshotGapsAndZeroCapital() throws Exception {
        snapshot(MON, 0, "CONFIRMED");
        snapshot(WED, 100, "CONFIRMED");
        report(MON, WED)
                .andExpect(jsonPath("$.data.daily[0].balance.performance.issues").value(hasItem("NO_PREVIOUS_SNAPSHOT")))
                .andExpect(jsonPath("$.data.daily[1].balance.performance.issues").value(hasItem("SNAPSHOT_MISSING")))
                .andExpect(jsonPath("$.data.daily[2].balance.performance.issues").value(hasItem("SNAPSHOT_GAP")))
                .andExpect(jsonPath("$.data.accountPerformance.returnPct").value(nullValue()));
        snapshot(TUE, 0, "CONFIRMED");
        flow(TUE);
        report(TUE, TUE)
                .andExpect(jsonPath("$.data.accountPerformance.profitKrw").value(0))
                .andExpect(jsonPath("$.data.accountPerformance.returnPct").value(nullValue()))
                .andExpect(jsonPath("$.data.accountPerformance.issues").value(hasItem("NON_POSITIVE_BASE")));
    }

    @Test void rejectsInvalidDatesAndUnauthorizedAccountsBeforeReadingAnyData() throws Exception {
        String query = "?from=" + TUE + "&to=" + WED;
        mvc.perform(get(PATH + query, account)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH + query, account).session(session(user, false))).andExpect(status().isForbidden());
        mvc.perform(get(PATH + query, account).session(session(user + 1, true))).andExpect(status().isNotFound());
        mvc.perform(get(PATH + query, newAccount(true)).session(session(user, true))).andExpect(status().isNotFound());
        for (var invalid : List.of("", "?from=2026-12-30", "?from=2026-12-30&to=2026-12-29",
                "?from=2025-01-01&to=2026-01-02", "?from=2999-01-01&to=2999-01-01")) {
            mvc.perform(get(PATH + invalid, account).session(session(user, true))).andExpect(status().isBadRequest());
        }
        db.update("UPDATE broker_accounts SET disconnected_at=now() WHERE id=?", account);
        mvc.perform(get(PATH + query, account).session(session(user, true))).andExpect(status().isNotFound());
    }
}
