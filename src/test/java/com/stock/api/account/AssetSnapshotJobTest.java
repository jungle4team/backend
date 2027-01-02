package com.stock.api.account;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.kis.KisAuthenticatedClient;
import com.stock.api.kis.KisBalanceClient.Balance;
import com.stock.api.kis.KisBalanceClient.Holding;
import com.stock.api.kis.KisReadRequest;
import com.stock.api.kis.KisServerQuotes;
import com.stock.api.kis.MockKisConfig;
import com.stock.api.market.quote.KisQuotes.Endpoint;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.market.kiwoom.LiveFeedFixture;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;

import static java.math.BigDecimal.ZERO;
import static java.time.format.DateTimeFormatter.BASIC_ISO_DATE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "asset.snapshot.enabled=true")
@ActiveProfiles("local")
@Import(MockKisConfig.class)
class AssetSnapshotJobTest {
    @Autowired AssetSnapshotJob job;
    @Autowired ApplicationContext context;
    @Autowired AssetSnapshotStore store;
    @Autowired BalanceService balances;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @MockitoBean KisAccountResolver accounts;
    @MockitoBean KisAuthenticatedClient reads;
    @MockitoBean KisServerQuotes serverQuotes;
    @MockitoBean KrxSessions sessions;

    private static final KisReadRequest.Balance BALANCE = new KisReadRequest.Balance();
    private static final String SYMBOL = "ZZ9T01";
    private long user, account;
    private Long stock;
    private LocalDate day;
    private Clock clock;

    @BeforeEach void setup() {
        user = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        account = newAccount();
        when(accounts.activeBindings()).thenReturn(List.of(new Binding(user, account)));
    }

    private long newAccount() {
        return db.queryForObject("""
                INSERT INTO broker_accounts(user_id, broker, is_mock, account_ref)
                VALUES (?, 'KIS', false, ?) RETURNING id
                """, Long.class, user, UUID.randomUUID());
    }

    @AfterEach void cleanup() {
        db.update("""
                DELETE FROM asset_snapshot_positions WHERE asset_snapshot_id IN
                (SELECT s.id FROM asset_snapshots s JOIN broker_accounts a ON a.id=s.broker_account_id
                 WHERE a.user_id=?)
                """, user);
        db.update("DELETE FROM asset_snapshots WHERE broker_account_id IN (SELECT id FROM broker_accounts WHERE user_id=?)", user);
        db.update("DELETE FROM broker_accounts WHERE user_id=?", user);
        db.update("DELETE FROM users WHERE id=?", user);
        if (stock != null) db.update("DELETE FROM stocks WHERE id=?", stock);
    }

    private void session(int date, String flag) {
        day = LocalDate.of(2035, 1, date);
        // A delayed close and a UTC system clock exercise both the session map and KST conversion.
        when(sessions.sessions()).thenReturn(Map.of(day,
                new KrxSessions.Hours(LocalTime.of(10, 0), LocalTime.of(16, 30))));
        clock = Clock.fixed(day.atTime(16, 35).atZone(AssetSnapshotJob.SEOUL).toInstant(), ZoneOffset.UTC);
        String key = day.format(BASIC_ISO_DATE);
        var request = new KisReadRequest.QuotePage(Endpoint.HOLIDAY,
                Map.of("BASS_DT", key, "CTX_AREA_FK", "", "CTX_AREA_NK", ""));
        when(serverQuotes.quote(request)).thenReturn(json.readTree("""
                {"rt_cd":"0","output":[{"bass_dt":"%s","opnd_yn":"%s"}]}
                """.formatted(key, flag)));
    }

    private void registerStock() {
        stock = db.queryForObject("""
                INSERT INTO stocks(market, symbol, isin, name, stock_type)
                VALUES ('KOSPI', ?, 'KR7000000001', 'snapshot test', 'COMMON') RETURNING id
                """, Long.class, SYMBOL);
    }

    private Balance balance(Clock at, boolean mismatch) {
        var holding = new Holding(SYMBOL, "test", 2, new BigDecimal("50.125"), new BigDecimal("100.25"),
                new BigDecimal("40"), ZERO, new BigDecimal("-20.25"), ZERO, new BigDecimal("80.0"), null);
        return new Balance(at.instant(), new BigDecimal("23"), new BigDecimal("-4"),
                new BigDecimal("76"), new BigDecimal("73"), new BigDecimal("100.2500"),
                new BigDecimal(mismatch ? "81" : "80"), new BigDecimal("-20.25"), List.of(holding));
    }

    @Test @org.springframework.transaction.annotation.Transactional
    void afterCollectorShutdownUsesOnlyPersistedLiveDayAndOnePersonalBalance(
            @Autowired TransactionTemplate tx) throws Exception {
        var feed = new LiveFeedFixture(db,tx,json);
        day = LiveFeedFixture.KEY.tradingDay();
        clock = Clock.offset(LiveFeedFixture.CLOCK,Duration.ofHours(5).plusMinutes(35));
        var restart = new AssetSnapshotJob(LiveFeedFixture.HOURS,feed.restarted(clock),accounts,balances,store);
        feed.backfill();
        restart.capture(clock);
        verifyNoInteractions(reads);
        feed.tail(true,false,false,0,"3");
        feed.disconnect();
        var nextDay = Clock.offset(clock,Duration.ofDays(1));
        assertNull(feed.restarted(nextDay).krxCalendar(nextDay).openDay());
        var after = new AssetSnapshotJob(LiveFeedFixture.HOURS,feed.restarted(clock),accounts,balances,store);
        when(reads.executeRead(user,account,BALANCE)).thenReturn(balance(clock,false));
        after.capture(clock);
        after.capture(Clock.offset(clock,Duration.ofMinutes(5)));
        verify(reads).executeRead(user,account,BALANCE);
        verifyNoInteractions(serverQuotes);
        assertTrue(store.capturedAccounts(day).contains(account));
    }

    @Test void savesSourceAmountsOnceAndKeepsFirstObservationOnConflict() {
        session(2, "Y");
        registerStock();
        when(reads.executeRead(user, account, BALANCE)).thenReturn(balance(clock, false), balance(clock, true));
        job.capture(clock);
        job.capture(Clock.offset(clock, Duration.ofMinutes(5)));
        verify(reads).executeRead(user, account, BALANCE);
        store.save(account, day, balances.get(user, account));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM asset_snapshots s JOIN asset_snapshot_positions p ON p.asset_snapshot_id=s.id
                WHERE s.broker_account_id=? AND s.trading_date=? AND s.status='CONFIRMED'
                AND s.total_assets_krw=76 AND s.net_assets_krw=73 AND s.deposit_krw=23
                AND s.d2_estimated_deposit_krw=-4 AND s.holdings_value_krw=80 AND s.purchase_amount_krw=100.25
                AND s.evaluation_pnl_krw=-20.25 AND s.fetched_at=? AND s.valuation_at IS NULL
                AND p.stock_id=? AND p.symbol=? AND p.quantity=2 AND p.average_price_krw=50.125
                AND p.purchase_amount_krw=100.25 AND p.valuation_price_krw=40
                AND p.evaluation_amount_krw=80 AND p.evaluation_pnl_krw=-20.25
                """, Integer.class, account, day, clock.instant().atOffset(ZoneOffset.UTC), stock, SYMBOL));
    }

    @Test void keepsSummaryAndAllPositionsWhenStockLinksAndNetAssetsAreMissing() {
        session(10, "Y");
        registerStock();
        var extraStocks = db.queryForList("""
                INSERT INTO stocks(market, symbol, isin, name, stock_type, is_active) VALUES
                ('KOSPI', 'ZZ9T02', 'KR7000000002', 'inactive', 'COMMON', false),
                ('KOSPI', 'ZZ9T03', 'KR7000000003', 'ambiguous', 'COMMON', true),
                ('KOSDAQ', 'ZZ9T03', 'KR7000000004', 'ambiguous', 'COMMON', true)
                RETURNING id
                """, Long.class);
        try {
            var holdings = List.of(SYMBOL, "ZZ9T02", "ZZ9T03", "ZZ9T04").stream()
                    .map(code -> new Holding(code, "test", 1, BigDecimal.TEN, BigDecimal.TEN,
                            BigDecimal.TEN, ZERO, ZERO, ZERO, BigDecimal.TEN, null)).toList();
            var total = BigDecimal.valueOf(40);
            when(reads.executeRead(user, account, BALANCE)).thenReturn(
                    new Balance(clock.instant(), ZERO, ZERO, total, null, total, total, ZERO, holdings));
            for (int minutes : List.of(0, 5, 10, 15, 20)) {
                job.capture(Clock.offset(clock, Duration.ofMinutes(minutes)));
            }
            verify(reads).executeRead(user, account, BALANCE);
            assertEquals(List.of(SYMBOL, "ZZ9T02", "ZZ9T03", "ZZ9T04"), db.queryForList("""
                    SELECT p.symbol FROM asset_snapshots s JOIN asset_snapshot_positions p ON p.asset_snapshot_id=s.id
                    WHERE s.broker_account_id=? AND s.trading_date=? AND s.status='CONFIRMED'
                    AND s.total_assets_krw=40 AND s.net_assets_krw IS NULL AND p.evaluation_amount_krw=10
                    AND ((p.symbol=? AND p.stock_id=?) OR (p.symbol<>? AND p.stock_id IS NULL))
                    ORDER BY p.symbol
                    """, String.class, account, day, SYMBOL, stock, SYMBOL));
        } finally {
            extraStocks.forEach(id -> db.update("DELETE FROM stocks WHERE id=?", id));
        }
    }

    @Test void rollsBackInvalidPositionAndRetriesOnlyFailedAccount() {
        session(3, "Y");
        long other = newAccount();
        when(accounts.activeBindings()).thenReturn(List.of(new Binding(user, account), new Binding(user, other)));
        var later = Clock.offset(clock, Duration.ofMinutes(5));
        // 정상 종목과 연결되지 않아도 저장하지만, 유효하지 않은 종목코드는 DB에서 거부한다.
        var invalid = new Holding("!", "invalid", 1, BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, ZERO, ZERO, ZERO, BigDecimal.ONE, null);
        when(reads.executeRead(user, account, BALANCE)).thenReturn(
                new Balance(clock.instant(), ZERO, ZERO, BigDecimal.ONE, null, BigDecimal.ONE,
                        BigDecimal.ONE, ZERO, List.of(invalid)), balance(later, true));
        when(reads.executeRead(user, other, BALANCE)).thenReturn(
                new Balance(clock.instant(), ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, List.of()));
        job.capture(clock);
        assertFalse(store.capturedAccounts(day).contains(account));
        assertTrue(store.capturedAccounts(day).contains(other));
        registerStock();
        job.capture(later);
        job.capture(later);
        verify(reads, times(2)).executeRead(user, account, BALANCE);
        verify(reads).executeRead(user, other, BALANCE);
        assertEquals("MISMATCH", db.queryForObject("""
                SELECT status FROM asset_snapshots WHERE broker_account_id=? AND holdings_value_krw=81
                """, String.class, account));
        assertEquals("CONFIRMED", db.queryForObject("""
                SELECT status FROM asset_snapshots WHERE broker_account_id=? AND NOT EXISTS
                (SELECT 1 FROM asset_snapshot_positions WHERE asset_snapshot_id=asset_snapshots.id)
                """, String.class, other));
    }

    @Test void noReadsOutsideConfirmedSessionWindow() {
        assertNotSame(context.getBean("taskScheduler", TaskScheduler.class),
                context.getBean("assetSnapshotScheduler", TaskScheduler.class));
        session(4, "Y");
        job.capture(Clock.offset(clock, Duration.ofMinutes(-1)));
        job.capture(Clock.offset(clock, Duration.ofMinutes(25)));
        job.capture(Clock.offset(clock, Duration.ofDays(1)));
        verifyNoInteractions(reads, accounts, serverQuotes);
    }

    @Test void skipsHolidayAndUnknownCalendar() {
        session(5, "N");
        job.capture(clock);
        session(6, "");
        job.capture(clock);
        verify(serverQuotes, times(2)).quote(any());
        verifyNoInteractions(reads);
    }

    @Test void retriesUnknownDayEvenWhenNextRunIsSlightlyEarly() {
        session(11, "");
        job.capture(Clock.offset(clock, Duration.ofMillis(120)));
        verifyNoInteractions(reads);
        session(11, "Y");
        var next = Clock.offset(clock, Duration.ofMinutes(5).plusMillis(40));
        when(reads.executeRead(user, account, BALANCE)).thenReturn(balance(next, false));
        job.capture(next);
        verify(serverQuotes, times(2)).quote(any());
        verify(reads).executeRead(user, account, BALANCE);
        assertTrue(store.capturedAccounts(day).contains(account));
    }

    @Test void unavailableServerCalendarDoesNotFallBackToPersonalAccounts() {
        session(9, "Y");
        when(accounts.activeBindings()).thenReturn(List.of(new Binding(user, account), new Binding(user, newAccount())));
        doThrow(new IllegalStateException()).when(serverQuotes).quote(any());
        job.capture(clock);
        verify(serverQuotes).quote(any());
        verifyNoInteractions(reads);
        assertFalse(store.capturedAccounts(day).contains(account));
    }

    @Test void disconnectDuringReadPreventsSnapshot() {
        session(8, "Y");
        registerStock();
        when(reads.executeRead(user, account, BALANCE)).thenAnswer(invocation -> {
            db.update("UPDATE broker_accounts SET disconnected_at=now() WHERE id=?", account);
            return balance(clock, false);
        });
        job.capture(clock);
        verify(reads).executeRead(user, account, BALANCE);
        assertFalse(store.capturedAccounts(day).contains(account));
    }

    @Test void rejectsStaleAndLateResponsesAndRecoversFromReadFailure() {
        session(7, "Y");
        registerStock();
        var later = Clock.offset(clock, Duration.ofMinutes(20));
        when(reads.executeRead(user, account, BALANCE)).thenThrow(new IllegalStateException())
                .thenReturn(balance(Clock.offset(clock, Duration.ofDays(-1)), false),
                        balance(Clock.offset(clock, Duration.ofMinutes(25)), false), balance(later, false));
        for (int minutes : List.of(0, 5, 10)) {
            job.capture(Clock.offset(clock, Duration.ofMinutes(minutes)));
            assertFalse(store.capturedAccounts(day).contains(account));
        }
        job.capture(later);
        assertTrue(store.capturedAccounts(day).contains(account));
    }
}
