package com.stock.api.kis;

import com.stock.api.auth.AccountMarketHandshake.Member;
import com.stock.api.auth.BrokerAccountService.ConnectionsChanged;
import com.stock.api.auth.KisAccountResolver;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KisPrivateExecutionsTest {
    private final KisAccountResolver accounts = mock(KisAccountResolver.class);
    private final KisVault vault = mock(KisVault.class);
    private final KisMarketClient client = mock(KisMarketClient.class);
    private final KisMarketAttachment notices = mock(KisMarketAttachment.class);

    private Member login(long user, String key) {
        var login = mock(Member.class);
        when(login.userId()).thenReturn(user);
        when(login.valid()).thenReturn(true);
        var auth = new KisAccountResolver.Authorized(new KisVault.Owner(user, UUID.randomUUID()),
                new KisVault.Sealed(1, new byte[12], new byte[16], new byte[32]));
        when(accounts.requireSingleActive(user)).thenReturn(user + 100);
        when(accounts.requireOwnedAccount(user, user + 100)).thenReturn(auth);
        when(vault.open(auth.owner(), auth.sealed())).thenReturn(
                new KisCredentials("REAL", key, "test", "00123456", "01", "owner" + user));
        return login;
    }

    @Test void ownerOnlySocketSurvivesOneTabAndIsRevokedWithoutTouchingOtherMembers() {
        try (var service = new KisPrivateExecutions(accounts, vault, client, notices, e -> {}, "public")) {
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

    @Test void serverKeyAndUnlinkedUsersNeverOpenAnExecutionSocket() {
        try (var service = new KisPrivateExecutions(accounts, vault, client, notices, e -> {}, "public")) {
            service.join(login(7, "public"));
            var unlinked = login(8, "other");
            when(accounts.requireSingleActive(8)).thenThrow(new IllegalStateException());
            service.join(unlinked);
            service.revalidate();
            verifyNoInteractions(notices, client);
        }
    }
}
