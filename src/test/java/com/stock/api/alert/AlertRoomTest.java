package com.stock.api.alert;

import com.stock.api.common.exception.ApiExceptionHandler;
import com.stock.api.kis.ReplayMarketProvider;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.recovery.MarketRecovery.Policy;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.market.stream.SubscriptionKey;
import com.stock.api.order.mock.InMemoryMockOrders;
import com.stock.api.order.port.OrderGateway.*;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.alert.AlertRoom.*;
import static com.stock.api.market.stream.MarketDataProvider.KST;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AlertRoomTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);
    private static final Instant OPEN = DAY.atTime(9, 0).atZone(KST).toInstant();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Rule BELOW = new Rule("005930", Venue.KRX, Condition.AT_OR_BELOW, 95L, null, null, null);
    private final AlertRooms rooms = new AlertRooms();
    private final VirtualAccount account = new VirtualAccount(UUID.randomUUID());
    private final AtomicBoolean authorized = new AtomicBoolean(true);
    private final List<MarketEvent> events = new ArrayList<>();
    @TempDir Path directory;
    private ReplayMarketProvider feed;
    private InMemoryMockOrders orders;
    private AlertRoom room;

    static String row(int seconds, long price, long volume) {
        var at = OPEN.plusSeconds(seconds);
        boolean trade = price > 0;
        var fields = new String[trade ? 47 : 63];
        Arrays.fill(fields, "0");
        fields[0] = "005930";
        fields[1] = at.atZone(KST).format(DateTimeFormatter.ofPattern("HHmmss"));
        if (trade) {
            fields[2] = Long.toString(price);
            fields[12] = "1";
            fields[13] = Long.toString(volume);
            fields[33] = "20261224";
            fields[34] = "20";
            fields[35] = "N";
            fields[46] = "2";
        } else {
            fields[3] = "101";
            fields[13] = "99";
            fields[23] = fields[33] = "10";
            fields[62] = "2";
        }
        return JSON.writeValueAsString(Map.of("at", at, "gen", 1, "venue", "KRX",
                "type", trade ? "trade" : "book", "fields", fields));
    }

    private void start(String... rows) throws Exception {
        var path = Files.write(directory.resolve("synthetic.jsonl"), List.of(rows));
        feed = new ReplayMarketProvider(path, 42, new Policy(5000, 10000, 90000, 12000), event -> {
            events.add((MarketEvent) event);
            rooms.market((MarketEvent) event);
        });
        var age = Duration.ofSeconds(5);
        orders = new InMemoryMockOrders(feed.clock(), age);
        orders.seed(new Balance(account, 1000, 0, Map.of()));
        room = new AlertRoom(42, feed, account, orders, age, authorized::get);
        rooms.bind(7, room);
    }

    @AfterEach void close() {
        rooms.unbind(7);
        if (feed != null) feed.close();
    }

    private Rule reservation(long quantity) {
        return new Rule("005930", Venue.KRX, Condition.AT_OR_BELOW, 95L, null, null,
                new Reservation(Side.BUY, 105, quantity));
    }

    @Test void oneVirtualLimitThenOneFillDespiteRepeatedMatchesAndReceipts() throws Exception {
        start(row(0, 0, 0), row(1, 95, 1), row(2, 94, 2), row(3, 0, 0), row(4, 93, 3));
        var saved = room.save(reservation(2));
        feed.advance(Duration.ofSeconds(2));
        assertEquals(Status.OPEN, room.list().getFirst().status());
        assertEquals(210, orders.balance(account).reservedCash());
        assertThrows(ResponseStatusException.class, () -> room.change(saved.id(), Action.RESUME));
        feed.advance(Duration.ofSeconds(2));
        assertEquals(Status.FILLED, room.list().getFirst().status());
        assertEquals(798, orders.balance(account).cash());
        var fill = room.inbox().getFirst();
        assertEquals(Kind.EXECUTION, fill.kind());
        assertEquals(101, fill.price());
        rooms.order(orders.find(new Key(account, fill.orderId())).orElseThrow());
        assertEquals(2, room.inbox().size());
        assertEquals(room.markRead(fill.id()), room.markRead(fill.id()));
        assertNotNull(room.inbox().getFirst().readAt());
    }

    @Test void firstReadUsesServerTimeButNeverPrecedesReplayEvent() throws Exception {
        start(row(0, 0, 0), row(1, 95, 1), row(2, 0, 0));
        room.save(BELOW);
        room.save(new Rule("005930", Venue.KRX, Condition.AT_OR_ABOVE, 90L, null, null, null));
        feed.advance(Duration.ofSeconds(1));
        var notices = room.inbox();
        assertEquals(2, notices.size());
        var at = OPEN.plusSeconds(1);
        var later = InstantSource.fixed(at.plusSeconds(60));
        var first = room.markRead(notices.getFirst().id(), InstantSource.fixed(OPEN));
        assertEquals(at, first.at());
        assertEquals(at, first.readAt());
        assertEquals(first, room.markRead(first.id(), later));
        assertEquals(later.instant(), room.markRead(notices.getLast().id(), later).readAt());
    }

    @Test void rejectionAndReplayOfSameEventOnlyNotifyOnce() throws Exception {
        start(row(0, 0, 0), row(1, 94, 1), row(2, 90, 2));
        room.save(reservation(100));
        feed.advance(Duration.ofSeconds(2));
        var rejected = room.inbox().getFirst();
        assertEquals(Rejection.INSUFFICIENT_CASH, rejected.reason());
        assertEquals(Status.REJECTED, room.list().getFirst().status());
        rooms.order(orders.find(new Key(account, rejected.orderId())).orElseThrow());
        assertEquals(2, room.inbox().size());
        assertEquals(0, orders.balance(account).reservedCash());
    }

    @Test void staleAndGapPricesNeverTriggerOnRecovery() throws Exception {
        start(row(0, 0, 0), row(1, 100, 1), row(6, 90, 2), row(7, 0, 0), row(8, 90, 9),
                row(9, 0, 0), row(10, 99, 10), row(11, 95, 11));
        room.save(BELOW);
        feed.advance(Duration.ofSeconds(1));
        assertTrue(room.list().getFirst().fresh());
        feed.advance(Duration.ofSeconds(5));
        assertFalse(room.list().getFirst().fresh());
        feed.advance(Duration.ofSeconds(4));
        assertTrue(room.inbox().isEmpty());
        assertEquals(99L, room.list().getFirst().latestPrice());
        rooms.market(events.get(2));
        assertTrue(room.inbox().isEmpty());
        feed.advance(Duration.ofSeconds(1));
        assertEquals(95, room.inbox().getFirst().price());
    }

    @Test void normalizedDropConditionPauseResumeAndCancellation() throws Exception {
        start(row(0, 0, 0), row(1, 90, 1), row(2, 0, 0), row(3, 96, 2), row(4, 95, 3));
        var drop = new Rule("005930", Venue.KRX, Condition.DROP_PERCENT, null, 100L, new BigDecimal("5.00"), null);
        var saved = room.save(drop);
        room.change(saved.id(), Action.PAUSE);
        assertThrows(ResponseStatusException.class, () -> room.save(
                new Rule("005930", Venue.KRX, Condition.DROP_PERCENT, null, 100L, BigDecimal.valueOf(5), null)));
        feed.advance(Duration.ofSeconds(1));
        assertTrue(room.inbox().isEmpty());
        room.change(saved.id(), Action.RESUME);
        var canceled = room.save(BELOW);
        room.change(canceled.id(), Action.CANCEL);
        assertThrows(ResponseStatusException.class, () -> room.change(canceled.id(), Action.RESUME));
        feed.advance(Duration.ofSeconds(3));
        assertEquals(1, room.inbox().size());
        assertEquals(saved.id(), room.inbox().getFirst().alertId());
        assertEquals(95, room.inbox().getFirst().price());
    }

    @Test void revokedScopeAndLiveTradesCannotExecute() throws Exception {
        start(row(0, 0, 0), row(1, 100, 1), row(2, 90, 2));
        room.save(reservation(1));
        feed.advance(Duration.ofSeconds(1));
        var t = (MarketEvent.Trade) events.getLast();
        var key = t.key();
        for (var wrong : List.of(new SubscriptionKey(42L, key.market(), key.channel()),
                new SubscriptionKey(43L, key.market(), key.channel(), key.source()))) {
            var tick = new com.stock.api.market.model.TradeTick("005930", DAY, t.tick().time(),
                    90, 1, 2, 0, "20", "N", "0", "2", t.tick().phase(),
                    t.tick().tradeStrengthPercent(), t.tick().changePercent());
            room.onMarket(new MarketEvent.Trade(wrong, 1, t.receivedAt(), t.status(), tick));
        }
        assertTrue(room.inbox().isEmpty());
        authorized.set(false);
        feed.advance(Duration.ofSeconds(1));
        assertEquals(0, orders.balance(account).reservedCash());
        assertThrows(ResponseStatusException.class, room::list);
    }

    @Test void onlyExplicitSaveAndVerifiedUserCanManageRules() throws Exception {
        start(row(0, 0, 0), row(1, 95, 1));
        var user = new java.util.concurrent.atomic.AtomicLong(7);
        var mvc = MockMvcBuilders.standaloneSetup(new AlertController(Optional.of(user::get), rooms))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        var url = "/api/price-alerts";
        mvc.perform(get(url)).andExpect(jsonPath("$.data").isEmpty());
        var body = JSON.writeValueAsString(BELOW);
        mvc.perform(post(url).contentType("application/json").content(body)).andExpect(status().isOk());
        mvc.perform(post(url).contentType("application/json").content(body)).andExpect(status().isConflict());
        mvc.perform(post(url).contentType("application/json").content(body.replace("95", "-1")))
                .andExpect(status().isBadRequest());
        var id = room.list().getFirst().id();
        user.set(0);
        mvc.perform(get(url + "?userId=7")).andExpect(status().isUnauthorized());
        user.set(8);
        mvc.perform(post(url + "/" + id + "/CANCEL?userId=7")).andExpect(status().isServiceUnavailable());
        assertEquals(Status.ACTIVE, room.list().getFirst().status());
    }

    @Test void twoBoundUsersCannotSeeOrChangeEachOthersRulesOrReceipts() throws Exception {
        start(row(0, 0, 0), row(1, 95, 1));
        var other = new VirtualAccount(UUID.randomUUID());
        orders.seed(new Balance(other, 500, 0, Map.of()));
        try (var second = new ReplayMarketProvider(directory.resolve("synthetic.jsonl"), 43,
                new Policy(5000, 10000, 90000, 12000), event -> rooms.market((MarketEvent) event))) {
            var secondRoom = new AlertRoom(43, second, other, orders, Duration.ofSeconds(5), () -> true);
            rooms.bind(8, secondRoom);
            var first = room.save(reservation(100));
            secondRoom.save(reservation(100));
            assertThrows(ResponseStatusException.class, () -> secondRoom.change(first.id(), Action.CANCEL));
            feed.advance(Duration.ofSeconds(1));
            var notice = room.inbox().getFirst();
            rooms.order(orders.find(new Key(account, notice.orderId())).orElseThrow());
            assertTrue(secondRoom.inbox().isEmpty());
            assertThrows(ResponseStatusException.class, () -> secondRoom.markRead(notice.id()));
            assertEquals(Status.ACTIVE, secondRoom.list().getFirst().status());
        } finally {
            rooms.unbind(8);
        }
    }

    @Test void reusedScopeRejectsPreviousProvidersSynchronousEvents() throws Exception {
        start(row(0, 0, 0), row(1, 100, 1), row(2, 100, 2), row(3, 100, 3));
        room.save(BELOW);
        feed.advance(Duration.ofSeconds(1));
        var otherTape = Files.write(directory.resolve("previous.jsonl"),
                List.of(row(0, 0, 0), row(1, 90, 2)));
        try (var previous = new ReplayMarketProvider(otherTape, 42, new Policy(5000, 10000, 90000, 12000),
                event -> rooms.market((MarketEvent) event))) {
            var key = new MarketKey("005930", Venue.KRX, DAY);
            for (var channel : com.stock.api.market.recovery.MarketRecovery.Channel.values())
                previous.acquire(new SubscriptionKey(42L, key, channel, previous.source()));
            previous.advance(Duration.ofSeconds(1));
            assertTrue(room.inbox().isEmpty());
            assertEquals(100, room.list().getFirst().latestPrice());
        }
    }

    @Test void requestGuardMustVerifyEachRequestBeforeResolvingRoom() throws Exception {
        start(row(0, 0, 0), row(1, 95, 1));
        record Member(long userId) {}
        String key = "authenticatedAccountSession";
        var request = new MockHttpServletRequest();
        request.getSession().setAttribute(key, new Member(7));
        request.setParameter("userId", "7");
        request.addHeader("X-User-Id", "7");
        var access = AlertAccess.verifiedRequest(request, key, Member.class, Member::userId);
        var mvc = MockMvcBuilders.standaloneSetup(new AlertController(Optional.of(access), rooms))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        var url = "/api/price-alerts";
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        request.setAttribute(key, "7");
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        request.setAttribute(key, new Member(7));
        mvc.perform(get(url)).andExpect(status().isOk());
        request.removeAttribute(key);
        mvc.perform(post(url).contentType("application/json").content(JSON.writeValueAsString(BELOW)))
                .andExpect(status().isUnauthorized());
        assertTrue(room.list().isEmpty());
    }

    @Test void sharedServerObserverNeverSubmitsOrMatchesAndOnlyAcceptsConfirmedReceipts() throws Exception {
        start(row(0, 0, 0), row(1, 95, 1), row(2, 0, 0), row(3, 94, 2));
        rooms.unbind(7);
        var market = new MarketKey("005930", Venue.KRX, DAY);
        room = AlertRoom.observe(42, feed, account, Duration.ofSeconds(5), market,
                result -> orders.find(result.order().key()).filter(result::equals).isPresent());
        rooms.bind(7, room);
        assertThrows(ResponseStatusException.class, () -> room.save(reservation(1)));
        assertThrows(ResponseStatusException.class, () -> room.save(
                new Rule("000660", Venue.KRX, Condition.AT_OR_BELOW, 95L, null, null, null)));
        room.save(BELOW);
        var key = new Key(account, UUID.randomUUID());
        var order = new LimitOrder(key, "005930", DAY, Side.BUY, 105, 1);
        orders.submit(order);
        rooms.order(new Receipt(order, OPEN, State.REJECTED, List.of(), Optional.of(Rejection.INVALID_ORDER)));
        assertTrue(room.inbox().isEmpty());
        var rejected = orders.submit(new LimitOrder(new Key(account, UUID.randomUUID()), "005930",
                DAY, Side.BUY, 105, 100));
        rooms.order(rejected);
        rooms.order(rejected);
        assertEquals(Kind.REJECTION, room.inbox().getFirst().kind());
        feed.advance(Duration.ofSeconds(3));
        assertEquals(Status.TRIGGERED, room.list().getFirst().status());
        assertEquals(2, room.inbox().size());
        assertEquals(State.OPEN, orders.find(key).orElseThrow().state());
    }

    @Test void cumulativeReceiptsDeduplicatePartialFillsAndRevocationClosesObserver() throws Exception {
        start(row(0, 0, 0), row(1, 95, 1));
        rooms.unbind(7);
        var confirmed = new AtomicReference<Receipt>();
        var market = new MarketKey("005930", Venue.KRX, DAY);
        room = AlertRoom.observe(42, feed, account, Duration.ofSeconds(5), market,
                receipt -> receipt.equals(confirmed.get()), authorized::get);
        rooms.bind(7, room);
        var order = new LimitOrder(new Key(account, UUID.randomUUID()), "005930", DAY, Side.BUY, 105, 2);
        var a = new Execution("a", new Fill(101, 1, OPEN.plusSeconds(1)));
        var b = new Execution("b", new Fill(102, 1, OPEN.plusSeconds(2)));
        var partial = new Receipt(order, OPEN, State.PARTIALLY_FILLED, List.of(a), Optional.empty());
        var filled = new Receipt(order, OPEN, State.FILLED, List.of(a, b), Optional.empty());
        confirmed.set(partial);
        rooms.order(partial);
        confirmed.set(filled);
        rooms.order(filled);
        rooms.order(filled);
        rooms.order(partial);
        assertEquals(List.of("b", "a"), room.inbox().stream().map(Notice::executionId).toList());
        authorized.set(false);
        rooms.order(filled);
        authorized.set(true);
        assertThrows(ResponseStatusException.class, room::inbox);
    }

    @Test void invalidRulesAndNonKrxReservationsFailBeforeSubscribing() throws Exception {
        start(row(0, 0, 0));
        for (var rule : List.of(reservation(0),
                new Rule("005930", Venue.NXT, Condition.AT_OR_BELOW, 95L, null, null, reservation(1).reservation()),
                new Rule("005930", Venue.KRX, Condition.DROP_PERCENT, 1L, 100L, BigDecimal.TEN, null),
                new Rule("005930", Venue.KRX, Condition.DROP_PERCENT, null, 100L, BigDecimal.ZERO, null))) {
            assertThrows(ResponseStatusException.class, () -> room.save(rule));
        }
        assertTrue(room.list().isEmpty());
    }
}
