package com.stock.api.auth;

import com.stock.api.account.CashFlowLedger;
import com.stock.api.account.CashFlowLedger.Direction;
import com.stock.api.account.CashFlowLedger.Entry;
import com.stock.api.account.CashFlowLedger.Statement;
import com.stock.api.auth.KisAccountResolver.Binding;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "market.krx.sessions[2024-02-08].open=09:00", "market.krx.sessions[2024-02-08].close=15:30",
        "market.krx.sessions[2024-02-13].open=09:00", "market.krx.sessions[2024-02-13].close=15:30"})
@ActiveProfiles("local")
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
@Transactional
class AssetChangeApiTest {
    private static final LocalDate FRI = LocalDate.of(2024, 3, 8);
    private static final LocalDate MON = FRI.plusDays(3);
    private static final String ROW = "$.data.changes[0].";
    @Autowired MockMvc mvc;
    @Autowired MockKisConfig.Stub kis;
    @Autowired CashFlowLedger ledger;
    @Autowired JdbcTemplate db;
    private long user, account;
    private MockHttpSession session;

    @BeforeEach void setup() {
        kis.reset();
        user = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        session = session(user, true);
        account = newAccount(false);
    }

    @AfterEach void noBrokerCalls() {
        assertTrue(kis.requests.isEmpty());
    }

    private MockHttpSession session(long owner, boolean consented) {
        var result = new MockHttpSession();
        result.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(owner, consented));
        return result;
    }

    private long newAccount(boolean mock) {
        long id = db.queryForObject("""
                INSERT INTO broker_accounts(user_id, broker, is_mock, account_ref, created_at)
                VALUES (?, 'KIS', ?, gen_random_uuid(), ?) RETURNING id
                """, Long.class, user, mock, close(FRI.minusDays(365)).atOffset(ZoneOffset.UTC));
        db.update("""
                INSERT INTO broker_account_credentials(broker_account_id, account_fingerprint, key_version, nonce, ciphertext)
                VALUES (?, ?, 1, ?, ?)
                """, id, ByteBuffer.allocate(32).putLong(id).array(), ByteBuffer.allocate(12).putLong(id).array(), new byte[32]);
        return id;
    }

    private static Instant close(LocalDate day) {
        return day.atTime(15, 35).atZone(ZoneId.of("Asia/Seoul")).toInstant();
    }

    private void snapshot(long id, LocalDate day, long assets, long pnl) {
        db.update("""
                INSERT INTO asset_snapshots(broker_account_id, trading_date, total_assets_krw, deposit_krw,
                    d2_estimated_deposit_krw, holdings_value_krw, purchase_amount_krw, evaluation_pnl_krw, fetched_at, status)
                VALUES (?, ?, ?, ?, ?, 100, ?, ?, ?, 'CONFIRMED')
                """, id, day, assets, assets - 100, assets - 100, 100 - pnl, pnl, close(day).atOffset(ZoneOffset.UTC));
    }

    private long history(long id, LocalDate day, boolean current) {
        return db.queryForObject("""
                INSERT INTO trading_history_days(broker_account_id, trading_day, fetched_at, checked_at, is_current)
                VALUES (?, ?, now(), now(), ?) RETURNING id
                """, Long.class, id, day, current);
    }

    private void trades(long dayId, Long profit) {
        db.update("""
                INSERT INTO broker_trade_profits(day_id, symbol, trade_type, buy_quantity, buy_amount_krw,
                    sell_quantity, sell_amount_krw, realized_profit_krw, fee_krw, tax_krw)
                VALUES (?, '005930', '현금', 2, 50, 0, 0, null, 1, 0),
                       (?, '000660', '현금', 0, 0, 1, 60, ?, 1, 2)
                """, dayId, dayId, profit);
    }

    private void partialOrder(long dayId, int amount) {
        db.update("""
                INSERT INTO broker_order_history(day_id, branch, order_no, ordered_at, symbol, side, status,
                    order_price_krw, quantity, filled_quantity, remaining_quantity, cancelled_quantity,
                    rejected_quantity, filled_amount_krw)
                VALUES (?, '', '001', now(), '005930', 'BUY', 'CANCELLED', 25, 3, 2, 0, 1, 0, ?),
                       (?, '', '002', now(), '000660', 'SELL', 'FILLED', 60, 1, 1, 0, 0, 0, 60)
                """, dayId, amount, dayId);
    }

    private void pair() {
        snapshot(account, FRI, 1000, 20);
        snapshot(account, MON, 1082, 25);
    }

    private void statement(int seconds, Integer expected, Entry... entries) {
        ledger.save(new Binding(user, account), new Statement(FRI, MON, close(FRI), close(MON),
                close(MON).plusSeconds(seconds), expected, List.of(entries)));
    }

    private String route(long id) {
        return "/api/accounts/" + id + "/asset-changes";
    }

    private ResultActions read(LocalDate from, LocalDate to) throws Exception {
        return mvc.perform(get(route(account)).param("from", from.toString()).param("to", to.toString())
                .session(session)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test void dailyChangesCannotExposeStoredTradesOutsideTheSameConsentWindow() throws Exception {
        db.update("UPDATE broker_accounts SET created_at=? WHERE id=?", close(MON).atOffset(ZoneOffset.UTC), account);
        snapshot(account, FRI, 1000, 20);
        trades(history(account, FRI, true), 15L);
        mvc.perform(get(route(account)).session(session).param("from", FRI.toString()).param("to", MON.toString()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HISTORY_CONSENT_REQUIRED"))
                .andExpect(jsonPath("$.data").doesNotExist());
        db.update("UPDATE broker_accounts SET history_consent_at=created_at WHERE id=?", account);
        read(FRI, FRI).andExpect(jsonPath(ROW + "tradeStatus").value("REPORTED"));
    }

    @Test void comparesAcrossWeekendOutsideRequestAndSeparatesTradesFromTransfers() throws Exception {
        pair();
        trades(history(account, MON, false), 400L);
        long revision = history(account, MON, true);
        trades(revision, 7L);
        partialOrder(revision, 50);
        long other = newAccount(false);
        snapshot(other, MON, 8000, 50);
        trades(history(other, MON, true), 1000L);
        var incoming = new Entry("in", close(FRI).plusSeconds(1), Direction.DEPOSIT, new BigDecimal("100.25"));
        var outgoing = new Entry("out", close(MON), Direction.WITHDRAWAL, new BigDecimal("30.25"));
        statement(10, 2, incoming, outgoing);
        statement(10, 2, incoming, outgoing);
        statement(8, 0);
        read(MON, MON).andExpect(jsonPath("$.data.changes.length()").value(1))
                .andExpect(jsonPath(ROW + "previousTradingDate").value(FRI.toString()))
                .andExpect(jsonPath(ROW + "previousTotalAssetsKrw").value(1000))
                .andExpect(jsonPath(ROW + "totalAssetsChangeKrw").value(82))
                .andExpect(jsonPath(ROW + "evaluationPnlChangeKrw").value(5))
                .andExpect(jsonPath(ROW + "tradeStatus").value("REPORTED"))
                .andExpect(jsonPath(ROW + "orderFills.buyQuantity").value(2))
                .andExpect(jsonPath(ROW + "orderFills.sellAmountKrw").value(60))
                .andExpect(jsonPath(ROW + "trades.buyAmountKrw").value(50))
                .andExpect(jsonPath(ROW + "trades.sellAmountKrw").value(60))
                .andExpect(jsonPath(ROW + "trades.realizedProfitKrw").value(7))
                .andExpect(jsonPath(ROW + "trades.feeKrw").value(2))
                .andExpect(jsonPath(ROW + "cashFlow.status").value("VERIFIED"))
                .andExpect(jsonPath(ROW + "cashFlow.depositsKrw").value(100.25))
                .andExpect(jsonPath(ROW + "cashFlow.withdrawalsKrw").value(30.25))
                .andExpect(jsonPath(ROW + "cashFlow.netFlowKrw").value(70))
                .andExpect(jsonPath(ROW + "changeExcludingCashFlowKrw").value(12))
                .andExpect(jsonPath(ROW + "unexplainedChangeKrw").value(0));
    }

    private void assertUnverified() throws Exception {
        read(MON, MON).andExpect(jsonPath(ROW + "totalAssetsChangeKrw").value(82))
                .andExpect(jsonPath(ROW + "cashFlow.status").value("UNVERIFIED"))
                .andExpect(jsonPath(ROW + "cashFlow.depositsKrw").value(nullValue()))
                .andExpect(jsonPath(ROW + "cashFlow.netFlowKrw").value(nullValue()))
                .andExpect(jsonPath(ROW + "changeExcludingCashFlowKrw").value(nullValue()))
                .andExpect(jsonPath(ROW + "unexplainedChangeKrw").value(nullValue()));
    }

    @Test void neverInfersTransfersFromDepositChangesOrIncompleteRecords() throws Exception {
        pair();
        assertUnverified();
        var entry = new Entry("partial", close(MON), Direction.DEPOSIT, BigDecimal.TEN);
        statement(1, null, entry);
        assertUnverified();
        statement(2, 2, entry);
        assertUnverified();
        ledger.save(new Binding(user, account), new Statement(FRI, MON, close(FRI).plusSeconds(1),
                close(MON), close(MON).plusSeconds(3), 1, List.of(entry)));
        assertUnverified();
    }

    @Test void verifiedZeroDiffersFromMissingAndDoesNotHideUnexplainedAmounts() throws Exception {
        pair();
        statement(1, 0);
        read(MON, MON).andExpect(jsonPath(ROW + "tradeStatus").value("UNCOLLECTED"))
                .andExpect(jsonPath(ROW + "trades").value(nullValue()))
                .andExpect(jsonPath(ROW + "cashFlow.status").value("VERIFIED"))
                .andExpect(jsonPath(ROW + "cashFlow.netFlowKrw").value(0))
                .andExpect(jsonPath(ROW + "changeExcludingCashFlowKrw").value(82))
                .andExpect(jsonPath(ROW + "unexplainedChangeKrw").value(nullValue()));
        history(account, MON, true);
        read(MON, MON).andExpect(jsonPath(ROW + "tradeStatus").value("NO_TRADES"))
                .andExpect(jsonPath(ROW + "trades.realizedProfitKrw").value(0))
                .andExpect(jsonPath(ROW + "unexplainedChangeKrw").value(77));
        statement(2, 1, new Entry("cash", close(MON), Direction.WITHDRAWAL, BigDecimal.TEN));
        read(MON, MON).andExpect(jsonPath(ROW + "cashFlow.netFlowKrw").value(-10))
                .andExpect(jsonPath(ROW + "changeExcludingCashFlowKrw").value(92));
    }

    @Test void missingSaleProfitNeverBecomesZero() throws Exception {
        pair();
        statement(1, 0);
        trades(history(account, MON, true), null);
        read(MON, MON).andExpect(jsonPath(ROW + "tradeStatus").value("INCOMPLETE"))
                .andExpect(jsonPath(ROW + "trades.sellAmountKrw").value(60))
                .andExpect(jsonPath(ROW + "trades.realizedProfitKrw").value(nullValue()))
                .andExpect(jsonPath(ROW + "unexplainedChangeKrw").value(nullValue()));
    }

    @Test void filledOrdersWithMissingOrConflictingProfitRowsAreNotZeroTradeDays() throws Exception {
        pair();
        statement(1, 0);
        long revision = history(account, MON, true);
        partialOrder(revision, 49);
        read(MON, MON).andExpect(jsonPath(ROW + "tradeStatus").value("INCOMPLETE"))
                .andExpect(jsonPath(ROW + "orderFills.buyAmountKrw").value(49))
                .andExpect(jsonPath(ROW + "trades").value(nullValue()))
                .andExpect(jsonPath(ROW + "unexplainedChangeKrw").value(nullValue()));
        trades(revision, 7L);
        read(MON, MON).andExpect(jsonPath(ROW + "tradeStatus").value("INCOMPLETE"))
                .andExpect(jsonPath(ROW + "unexplainedChangeKrw").value(nullValue()));
    }

    @Test void knownHolidayUsesLastScheduledSessionAndPreservesReconciliationFlags() throws Exception {
        var before = LocalDate.of(2024, 2, 8);
        var after = LocalDate.of(2024, 2, 13);
        snapshot(account, before, 2000, 20);
        db.update("UPDATE asset_snapshots SET status='MISMATCH' WHERE broker_account_id=?", account);
        snapshot(account, after, 2000, 20);
        read(after, after).andExpect(jsonPath(ROW + "comparisonStatus").value("AVAILABLE"))
                .andExpect(jsonPath(ROW + "previousSnapshotStatus").value("MISMATCH"))
                .andExpect(jsonPath(ROW + "snapshotStatus").value("CONFIRMED"))
                .andExpect(jsonPath(ROW + "totalAssetsChangeKrw").value(0))
                .andExpect(jsonPath(ROW + "cashFlow.status").value("UNVERIFIED"));
    }

    @Test void noPreviousOrMissingSessionDoesNotTurnIntoSingleDayChange() throws Exception {
        snapshot(account, FRI, 1000, 20);
        snapshot(account, MON.plusDays(1), 900, -50);
        snapshot(account, MON.plusDays(2), 880, -60);
        read(FRI, MON.plusDays(2)).andExpect(jsonPath("$.data.changes.length()").value(3))
                .andExpect(jsonPath(ROW + "comparisonStatus").value("NO_PREVIOUS_SNAPSHOT"))
                .andExpect(jsonPath(ROW + "totalAssetsChangeKrw").value(nullValue()))
                .andExpect(jsonPath("$.data.changes[1].comparisonStatus").value("SNAPSHOT_GAP"))
                .andExpect(jsonPath("$.data.changes[1].totalAssetsChangeKrw").value(nullValue()))
                .andExpect(jsonPath("$.data.changes[2].totalAssetsChangeKrw").value(-20))
                .andExpect(jsonPath("$.data.changes[2].evaluationPnlChangeKrw").value(-10));
        read(MON, MON).andExpect(jsonPath("$.data.changes").isEmpty());
    }

    @Test void requiresAnActiveOwnedAccountAndValidDates() throws Exception {
        pair();
        String query = "?from=" + MON + "&to=" + MON;
        mvc.perform(get(route(account) + query)).andExpect(status().isUnauthorized());
        mvc.perform(get(route(account) + query).session(session(user, false))).andExpect(status().isForbidden());
        mvc.perform(get(route(account) + query).session(session(user + 1, true)).param("userId", "" + user))
                .andExpect(status().isNotFound());
        read(FRI.minusDays(365), FRI).andExpect(jsonPath("$.data.changes.length()").value(1));
        for (String invalid : List.of("", "?from=2024-03-11", "?from=2024-02-30&to=2024-03-11",
                "?from=2023-03-10&to=2024-03-10", "?from=2024-03-11&to=2024-03-10",
                "?from=2999-01-01&to=2999-01-01")) {
            mvc.perform(get(route(account) + invalid).session(session)).andExpect(status().isBadRequest());
        }
        db.update("UPDATE broker_accounts SET disconnected_at=now() WHERE id=?", account);
        for (long id : List.of(account, newAccount(true), -1L))
            mvc.perform(get(route(id) + query).session(session)).andExpect(status().isNotFound());
    }

    @Test void rejectsInvalidOrDuplicateTransfers() {
        pair();
        var entry = new Entry("same", close(MON), Direction.DEPOSIT, BigDecimal.ONE);
        assertThrows(IllegalArgumentException.class, () -> statement(1, 1,
                new Entry("early", close(FRI), Direction.DEPOSIT, BigDecimal.ONE)));
        assertThrows(DuplicateKeyException.class, () -> statement(2, 2, entry, entry));
    }

    @Test void rejectsTransfersFromOtherUsers() {
        pair();
        assertThrows(ResponseStatusException.class, () -> ledger.save(new Binding(user + 1, account),
                new Statement(FRI, MON, close(FRI), close(MON), close(MON), 0, List.of())));
    }
}
