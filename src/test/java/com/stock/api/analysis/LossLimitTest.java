package com.stock.api.analysis;

import com.stock.api.analysis.LossLimitUsage.*;
import com.stock.api.auth.KisAccountResolver;
import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.kis.*;
import com.stock.api.kis.KisOrderHistory.*;
import com.stock.api.kis.KisPeriodProfit.Trade;
import com.stock.api.kis.KisReadRequest.PeriodOrders;
import com.stock.api.kis.KisReadRequest.PeriodProfits;
import com.stock.api.market.quote.KrxSessions;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.*;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static com.stock.api.analysis.LossLimitService.SEOUL;
import static java.math.BigDecimal.valueOf;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("local")
@Import(MockKisConfig.class)
@AutoConfigureMockMvc
@Transactional
class LossLimitTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 29);
    private static final Instant AT = DAY.atTime(10, 0).atZone(SEOUL).toInstant();
    private static final Instant NEXT = DAY.plusDays(1).atStartOfDay(SEOUL).toInstant();
    private static final Clock CLOCK = Clock.fixed(AT, SEOUL);
    @Autowired LossLimitService limits;
    @Autowired JdbcTemplate db;
    private Binding owner;

    @BeforeEach void setUp() {
        long user = db.queryForObject("INSERT INTO users(status) VALUES ('ACTIVE') RETURNING id", Long.class);
        long account = db.queryForObject("""
                INSERT INTO broker_accounts(user_id, broker, is_mock, account_ref)
                VALUES (?, 'KIS', false, gen_random_uuid()) RETURNING id
                """, Long.class, user);
        db.update("""
                INSERT INTO broker_account_credentials(broker_account_id, account_fingerprint, key_version, nonce, ciphertext)
                VALUES (?, ?, 1, ?, ?)
                """, account, ByteBuffer.allocate(32).putLong(account).array(), ByteBuffer.allocate(12).putLong(account).array(),
                new byte[32]);
        owner = new Binding(user, account);
    }

    @Test void raiseStartsAtSeoulMidnightAndCanBeReplacedBeforeThen() {
        limits.change(owner, 0, 100, CLOCK);
        limits.change(owner, 1, 300, CLOCK);
        var amended = limits.change(owner, 2, 200, CLOCK);
        assertEquals(100, amended.current().limitKrw());
        assertEquals(200, amended.scheduled().limitKrw());
        assertEquals(NEXT, amended.scheduled().effectiveAt());
        assertEquals(1, limits.forCollection(owner, NEXT.minusSeconds(1)).version());
        assertEquals(3, limits.forCollection(owner, NEXT).version());
    }

    @Test void cancelledOrSupersededRaisesCannotReactivate() {
        limits.change(owner, 0, 100, CLOCK);
        limits.change(owner, 1, 200, CLOCK);
        assertNull(limits.change(owner, 2, 100, CLOCK).scheduled());
        assertEquals(100, limits.forCollection(owner, NEXT).limitKrw());
        limits.change(owner, 3, 300, CLOCK);
        assertEquals(50, limits.change(owner, 4, 50, CLOCK).current().limitKrw());
        assertEquals(50, limits.forCollection(owner, NEXT).limitKrw());
        assertEquals(5, limits.history(owner, null).items().size());
    }

    @Test void samplingPreservesEarlierPolicyAndSkipsDuplicatesOrInFlightChanges() {
        limits.change(owner, 0, 100, CLOCK);
        limits.observe(owner, 1, AT.minusSeconds(1), valueOf(999));
        limits.observe(owner, 1, AT, valueOf(80));
        limits.observe(owner, 1, AT, valueOf(200));
        var changed = limits.change(owner, 1, 50, Clock.fixed(AT.plusSeconds(10), SEOUL));
        assertEquals(100, changed.today().latest().limitKrw());
        limits.observe(owner, 1, AT.plusSeconds(11), valueOf(999));
        limits.observe(owner, 2, AT.plusSeconds(12), valueOf(30));
        var day = limits.observedDays(owner.accountId(), DAY, DAY).get(DAY);
        assertEquals(2, day.observationCount());
        assertEquals(1, day.peak().policyVersion());
        assertEquals(Level.NEAR, day.peak().level());
        assertEquals(Level.NORMAL, day.latest().level());
        assertEquals(2, day.latest().policyVersion());
        assertEquals(20, day.latest().remainingKrw().intValueExact());
    }

    @Test void comparesUnroundedRatesAndDoesNotCapAt100() {
        assertEquals(Level.NORMAL, observation("79.9999999").level());
        assertEquals(Level.NEAR, observation("80").level());
        assertEquals(Level.NEAR, observation("99.9999999").level());
        assertEquals(Level.REACHED, observation("100").level());
        assertEquals(140, observation("140").usagePct().intValueExact());
        assertEquals(0, observation("140").remainingKrw().signum());
    }

    private static Observation observation(String amount) {
        return Observation.of(AT, 1, 100, new BigDecimal(amount), Basis.ORDER_GROSS_LOSS_V1);
    }

    @Test void jobSkipsOffHoursAndUnconfiguredAccountsThenSavesVerifiedLossWithoutOffsetOrFees() {
        var client = mock(KisAuthenticatedClient.class);
        var accounts = mock(KisAccountResolver.class);
        when(accounts.activeBindings()).thenReturn(List.of(owner));
        var hours = new KrxSessions.Hours(LocalTime.of(10, 0), LocalTime.of(15, 30));
        var job = new LossLimitJob(new KrxSessions(Map.of(DAY, hours)), accounts, client, limits);
        job.collect(Clock.fixed(AT.minusSeconds(1), SEOUL));
        job.collect(Clock.fixed(AT.plusSeconds(6 * 3600), SEOUL));
        job.collect(Clock.fixed(NEXT, SEOUL));
        verifyNoInteractions(accounts);
        job.collect(CLOCK);
        verifyNoInteractions(client);
        limits.change(owner, 0, 100, CLOCK);
        when(client.executeRead(eq(owner.userId()), eq(owner.accountId()), any(PeriodOrders.class)))
                .thenReturn(List.of(sale("1", 20), sale("2", 140)));
        // Two receipts at a unit cost of 100. Net = -40 - 3. Only the first receipt consumed 80.
        when(client.executeRead(eq(owner.userId()), eq(owner.accountId()), any(PeriodProfits.class)))
                .thenReturn(KisPeriodProfit.fromTrades(List.of(trade(2, 160, -43L))));
        job.collect(CLOCK);
        var sample = limits.observedDays(owner.accountId(), DAY, DAY).get(DAY).latest();
        assertEquals(80, sample.usedLossKrw().intValueExact());
        assertEquals(20, sample.remainingKrw().intValueExact());
        assertEquals(Level.NEAR, sample.level());
        assertEquals(Basis.ORDER_GROSS_LOSS_V1, sample.basis());
    }

    @Test void onlyMatchedReceiptsYieldUsageAndConfirmedNoSalesIsZero() {
        var first = sale("1", 80);
        var order = List.of(first);
        var trade = trade(1, 80, -20L);
        assertEquals(0, LossLimitJob.grossLoss(AT, List.of(), List.of()).signum());
        assertNull(LossLimitJob.grossLoss(AT, List.of(), List.of(trade)));
        assertNull(LossLimitJob.grossLoss(AT, order, List.of()));
        assertNull(LossLimitJob.grossLoss(AT, List.of(first, first), List.of(trade(2, 160, -40L))));
        assertNull(LossLimitJob.grossLoss(AT, order, List.of(trade(1, 79, -21L))));
        assertNull(LossLimitJob.grossLoss(AT, order, List.of(trade(1, 80, null))));
        assertNull(LossLimitJob.grossLoss(AT, order, List.of(trade(1, 80, -19L))));
        assertNull(LossLimitJob.grossLoss(NEXT, order, List.of(trade)));
    }

    @Test void rejectsSameDayBuysAndSalesWithUnclearOrderCosts() {
        var buy = new Entry("2", null, OrderRole.ORIGINAL, AT.atZone(SEOUL).toOffsetDateTime(), "005930",
                OrderVenue.KRX, null, Side.BUY, "지정가", Status.FILLED, valueOf(100),
                1, 1, 0, 0, 0, valueOf(100), null, "00001", null, null, null, false);
        var mixed = new Trade(DAY, "005930", null, "현금", null, valueOf(100), 1, 100,
                null, 1, 80, -20L, null, 0L, 0L);
        assertNull(LossLimitJob.grossLoss(AT, List.of(buy, sale("1", 80)), List.of(mixed)));
    }

    @Test void failedOrMismatchedSamplesStayMissingUntilConfirmedEmpty() {
        var client = mock(KisAuthenticatedClient.class);
        var accounts = mock(KisAccountResolver.class);
        when(accounts.activeBindings()).thenReturn(List.of(owner));
        var hours = new KrxSessions.Hours(LocalTime.of(10, 0), LocalTime.of(15, 30));
        var job = new LossLimitJob(new KrxSessions(Map.of(DAY, hours)), accounts, client, limits);
        limits.change(owner, 0, 100, CLOCK);
        when(client.executeRead(eq(owner.userId()), eq(owner.accountId()), any(PeriodOrders.class)))
                .thenThrow(new IllegalStateException()).thenReturn(List.of(sale("1", 80))).thenReturn(List.of());
        when(client.executeRead(eq(owner.userId()), eq(owner.accountId()), any(PeriodProfits.class)))
                .thenReturn(KisPeriodProfit.fromTrades(List.of()));
        job.collect(CLOCK);
        job.collect(Clock.fixed(AT.plusSeconds(300), SEOUL));
        assertTrue(limits.observedDays(owner.accountId(), DAY, DAY).isEmpty());
        job.collect(Clock.fixed(AT.plusSeconds(600), SEOUL));
        var day = limits.observedDays(owner.accountId(), DAY, DAY).get(DAY);
        assertEquals(1, day.observationCount());
        assertEquals(0, day.latest().usedLossKrw().signum());
    }

    private static Entry sale(String number, long amount) {
        return new Entry(number, null, OrderRole.ORIGINAL, AT.atZone(SEOUL).toOffsetDateTime(), "005930",
                OrderVenue.KRX, null, Side.SELL, "지정가", Status.FILLED, valueOf(amount),
                1, 1, 0, 0, 0, valueOf(amount), null, "00001", null, null, null, false);
    }

    private static Trade trade(long qty, long amount, Long reported) {
        return new Trade(DAY, "005930", null, "현금", null, valueOf(100), 0, 0, null, qty, amount,
                reported, null, 1L, 2L);
    }
}
