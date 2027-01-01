package com.stock.api.auth;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderIdleTest {
    @Test void idleLockIsStickyAcrossRequestsUntilReauthentication() {
        var now = new AtomicLong();
        var login = new AccountSession(1,true,now::get);
        now.set(Duration.ofMinutes(29).toNanos());
        assertFalse(login.ordersLocked());
        now.set(Duration.ofMinutes(30).toNanos());
        assertTrue(login.ordersLocked());
        assertFalse(login.beginOrderInteraction());
        assertFalse(login.beginOrderInteraction());
        var replacement = new AccountSession(1,true,now::get);
        assertTrue(replacement.beginOrderInteraction());
        assertTrue(login.ordersLocked());
    }

    @Test void orderInteractionRestartsTheWindowButPollingDoesNot() {
        var now = new AtomicLong();
        var login = new AccountSession(1,true,now::get);
        now.set(Duration.ofMinutes(29).toNanos());
        assertTrue(login.beginOrderInteraction());
        now.set(Duration.ofMinutes(58).toNanos());
        assertFalse(login.ordersLocked());
        now.set(Duration.ofMinutes(59).toNanos());
        assertTrue(login.ordersLocked());
    }
}
