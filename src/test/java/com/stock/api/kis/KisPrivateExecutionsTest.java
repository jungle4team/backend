package com.stock.api.kis;

import com.stock.api.auth.AccountMarketHandshake.Member;
import com.stock.api.auth.BrokerAccountService.ConnectionsChanged;
import com.stock.api.auth.KisAccountResolver;
import com.stock.api.market.candle.JdbcCandleStore;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.stream.MarketDataProvider;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KisPrivateExecutionsTest {
    private final KisAccountResolver accounts = mock(KisAccountResolver.class);
    private final KisVault vault = mock(KisVault.class);
    private final KisMarketClient client = mock(KisMarketClient.class);
    private final KisMarketAttachment notices = mock(KisMarketAttachment.class);

    private final KisServerQuotes publicQuotes = new KisServerQuotes(mock(KisGateway.class), true,
            "public", "secret", "075b8061999d019eaac2e532c27cb0bfdab590be7d25cabde6ddf048ccaf24b8");

    private Member login(long user, String key) {
        var login = mock(Member.class);
        when(login.userId()).thenReturn(user);
        when(login.valid()).thenReturn(true);
        when(login.permits(user+100)).thenReturn(true);
        var auth = new KisAccountResolver.Authorized(new KisVault.Owner(user, UUID.randomUUID()),
                new KisVault.Sealed(1, new byte[12], new byte[16], new byte[32]));
        when(accounts.requireSingleActive(user)).thenReturn(user + 100);
        when(accounts.requireOwnedAccount(user, user + 100)).thenReturn(auth);
        when(vault.open(auth.owner(), auth.sealed())).thenReturn(
                new KisCredentials("REAL", key, "test", "00123456", "01", "owner" + user));
        return login;
    }

    @Test void anotherMemberCanOpenAndReleaseAChartWhilePrivateAttachmentIsBlocked() throws Exception {
        var first = login(1, "first");
        var second = login(2, "second");
        when(accounts.requireSingleActive(2)).thenThrow(new IllegalStateException("No account"));
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertTrue(resume.await(15, TimeUnit.SECONDS));
            return null;
        }).when(notices).attach(eq(1L), eq(101L), any(), eq("owner1"), any());

        var gateway = mock(KisGateway.class);
        var quotes = new KisServerQuotes(gateway, true, "server", "secret");
        when(gateway.issueKey(quotes.keys())).thenReturn(new KisGateway.Token("test", Instant.now().plusSeconds(1800)));
        var uplink = new MockMarketUplink(client);
        var candles = mock(JdbcCandleStore.class);
        when(candles.source()).thenReturn(MarketDataProvider.Source.LIVE);
        try (var service = new KisPrivateExecutions(accounts, vault, client, notices, e -> {}, quotes.reservations());
             var access = new KisMarketAccess(quotes, client, candles, e -> {}, Optional.of(service));
             var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var opening = tasks.submit(() -> access.authorize(first).orElseThrow());
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                tasks.submit(() -> {
                    var scope = access.authorize(second).orElseThrow();
                    var market = new MarketKey("000660", MarketKey.Venue.KRX, scope.tradingDay());
                    try (var chart = scope.openChart().apply(market)) {
                        uplink.acknowledgeHynix();
                        uplink.book();
                        assertEquals(KisChartSubscription.BookState.READY, chart.view().state());
                    } finally {
                        access.release(scope);
                    }
                    return null;
                }).get(10, TimeUnit.SECONDS);
            } finally {
                resume.countDown();
            }
            access.release(opening.get(5, TimeUnit.SECONDS));
        }
    }

    @Test void ownerOnlySocketSurvivesOneTabAndIsRevokedWithoutTouchingOtherMembers() {
        try (var service = new KisPrivateExecutions(accounts, vault, client, notices, e -> {}, publicQuotes.reservations())) {
            var one = login(1, "first");
            var two = login(2, "second");
            var leave = service.join(one);
            var other = login(1, "first");
            service.join(other);
            var done = service.join(two);
            var a = ArgumentCaptor.forClass(BooleanSupplier.class);
            var b = ArgumentCaptor.forClass(BooleanSupplier.class);
            verify(notices).attach(eq(1L), eq(101L), any(), eq("owner1"), a.capture());
            verify(notices).attach(eq(2L), eq(102L), any(), eq("owner2"), b.capture());
            leave.run();
            assertTrue(a.getValue().getAsBoolean());
            service.changed(new ConnectionsChanged(1));
            assertFalse(a.getValue().getAsBoolean());
            assertTrue(b.getValue().getAsBoolean());
            done.run();
            assertFalse(b.getValue().getAsBoolean());
            verify(client, times(2)).release(any());
            verify(client, never()).snapshot(any(), any(), any(), any());
        }
    }

    @Test void slowRevalidationDoesNotBlockOtherMembersJoiningChangingOrLeaving() throws Exception {
        try (var service = new KisPrivateExecutions(accounts, vault, client, notices, e -> {}, publicQuotes.reservations());
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            service.join(login(1, "first"));
            var two = login(2, "second");
            var entered = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            when(accounts.requireSingleActive(1)).thenAnswer(call -> {
                entered.countDown();
                assertTrue(resume.await(10, TimeUnit.SECONDS));
                return 101L;
            });
            var blocked = threads.submit(service::revalidate);
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                threads.submit(() -> {
                    var leave = service.join(two);
                    service.changed(new ConnectionsChanged(2));
                    leave.run();
                }).get(3, TimeUnit.SECONDS);
                verify(notices).attach(eq(2L), eq(102L), any(), eq("owner2"), any());
                verify(client).release(any());
            } finally {
                resume.countDown();
            }
            blocked.get(3, TimeUnit.SECONDS);
        }
    }

    @Test void changedAccountDiscardsLateOwnershipLookupBeforeAttachment() throws Exception {
        try (var service = new KisPrivateExecutions(accounts, vault, client, notices, e -> {}, publicQuotes.reservations());
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var member = login(1, "first");
            var owner = accounts.requireOwnedAccount(1, 101);
            var entered = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            when(accounts.requireOwnedAccount(1, 101)).thenAnswer(call -> {
                entered.countDown();
                assertTrue(resume.await(10, TimeUnit.SECONDS));
                return owner;
            }).thenReturn(owner);
            var joining = threads.submit(() -> service.join(member));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                threads.submit(() -> service.changed(new ConnectionsChanged(1))).get(3, TimeUnit.SECONDS);
            } finally {
                resume.countDown();
            }
            var leave = joining.get(3, TimeUnit.SECONDS);
            verifyNoInteractions(notices, client);
            service.revalidate();
            verify(notices).attach(eq(1L), eq(101L), any(), eq("owner1"), any());
            leave.run();
        }
    }

    private enum Invalidation { CHANGE, LEAVE, LOGOUT, SHUTDOWN }

    @ParameterizedTest
    @EnumSource(Invalidation.class)
    void invalidationDuringAttachmentCannotPublishOldSocket(Invalidation reason) throws Exception {
        try (var service = new KisPrivateExecutions(accounts, vault, client, notices, e -> {}, publicQuotes.reservations());
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var member = login(1, "first");
            var leave = service.join(member);
            service.changed(new ConnectionsChanged(1));
            var entered = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var callbacks = new CopyOnWriteArrayList<BooleanSupplier>();
            doAnswer(call -> {
                callbacks.add(call.getArgument(4));
                if (callbacks.size() == 1) {
                    entered.countDown();
                    assertTrue(resume.await(10, TimeUnit.SECONDS));
                }
                return null;
            }).when(notices).attach(eq(1L), eq(101L), any(), any(), any());

            var blocked = threads.submit(service::revalidate);
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertFalse(callbacks.getFirst().getAsBoolean());
                threads.submit(() -> {
                    switch (reason) {
                        case CHANGE -> {
                            service.changed(new ConnectionsChanged(1));
                            service.join(login(1, "replacement"));
                        }
                        case LEAVE -> leave.run();
                        case LOGOUT -> when(member.valid()).thenReturn(false);
                        case SHUTDOWN -> service.close();
                    }
                }).get(3, TimeUnit.SECONDS);
            } finally {
                resume.countDown();
            }
            blocked.get(3, TimeUnit.SECONDS);
            assertFalse(callbacks.getFirst().getAsBoolean());
            verify(client, times(2)).release(any());
            if (reason == Invalidation.CHANGE) {
                assertEquals(2, callbacks.size());
                assertTrue(callbacks.getLast().getAsBoolean());
            }
        }
    }

    @Test void serverKeyAndUnlinkedUsersNeverOpenAnExecutionSocket() {
        try (var service = new KisPrivateExecutions(accounts, vault, client, notices, e -> {}, publicQuotes.reservations())) {
            service.join(login(7, "public"));
            service.join(login(9, "collector-fixture"));
            var unlinked = login(8, "other");
            when(accounts.requireSingleActive(8)).thenThrow(new IllegalStateException());
            service.join(unlinked);
            service.revalidate();
            verifyNoInteractions(notices, client);
        }
    }

    @Test void notificationStreamOwnsAnIndependentAccountBoundLease() {
        try (var service = new KisPrivateExecutions(accounts,vault,client,notices,e -> {}, publicQuotes.reservations())) {
            var chart = login(1, "first");
            var stream = login(1, "first");
            var releaseStream = service.subscribe(stream);
            var releaseChart = service.join(chart);
            var active = ArgumentCaptor.forClass(BooleanSupplier.class);
            verify(notices).attach(eq(1L),eq(101L),any(),eq("owner1"),active.capture());
            releaseChart.run();
            service.revalidate();
            assertTrue(active.getValue().getAsBoolean());
            when(stream.valid()).thenReturn(false);
            assertFalse(active.getValue().getAsBoolean());
            service.revalidate();
            releaseStream.run();
            verify(client, times(1)).release(any());
        }
    }

    @Test void notificationLeaseCannotFollowAChangedAccount() {
        try (var service = new KisPrivateExecutions(accounts,vault,client,notices,e -> {}, publicQuotes.reservations())) {
            var member = login(1,"first");
            when(member.permits(101L)).thenReturn(false);
            service.subscribe(member);
            service.revalidate();
            verifyNoInteractions(notices,client);
        }
    }
}
