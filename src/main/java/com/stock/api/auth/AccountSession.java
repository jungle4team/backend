package com.stock.api.auth;

import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import java.security.SecureRandom;
import java.util.Base64;
import java.time.Duration;
import java.util.function.LongSupplier;

/** 로그인 처리에서 검증된 회원과 필수 동의 상태로만 생성한다. 요청 본문으로 받지 않는다. */
public final class AccountSession implements HttpSessionBindingListener {
    public static final String ATTRIBUTE = "authenticatedAccountSession";
    private final long userId;
    private final boolean consented;
    private final String csrfToken;

    private static final long ORDER_IDLE = Duration.ofMinutes(30).toNanos();
    private final LongSupplier ticker;
    private final MemberSessions sessions;
    private long lastInteraction;
    private boolean orderLock;

    AccountSession(long userId, boolean consented) {
        this(userId, consented, System::nanoTime);
    }

    AccountSession(long userId, boolean consented, LongSupplier ticker) {
        this(userId, consented, ticker, null);
    }

    AccountSession(long userId, boolean consented, MemberSessions sessions) {
        this(userId, consented, System::nanoTime, sessions);
    }

    private AccountSession(long userId, boolean consented, LongSupplier ticker, MemberSessions sessions) {
        this.sessions = sessions;
        this.ticker = ticker;
        lastInteraction = ticker.getAsLong();
        if (userId <= 0) throw new IllegalArgumentException();
        this.userId = userId;
        this.consented = consented;
        byte[] token = new byte[32];
        new SecureRandom().nextBytes(token);
        this.csrfToken = Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }

    // Polling, SSE, quote updates and repeated guard checks must not keep trading unlocked.
    // Only replacing this authenticated session after reauthentication clears an idle lock.
    synchronized boolean ordersLocked() { return checkIdle(ticker.getAsLong()); }

    synchronized boolean beginOrderInteraction() {
        long now = ticker.getAsLong();
        if (checkIdle(now)) return false;
        lastInteraction = now;
        return true;
    }

    private boolean checkIdle(long now) {
        long elapsed = now - lastInteraction;
        if (elapsed < 0 || elapsed >= ORDER_IDLE) orderLock = true;
        return orderLock;
    }

    @Override public void valueBound(HttpSessionBindingEvent event) {
        if (sessions != null) sessions.added(userId, event.getSession());
    }

    @Override public void valueUnbound(HttpSessionBindingEvent event) {
        if (sessions != null) sessions.removed(userId, event.getSession());
    }

    public long userId() { return userId; }
    boolean consented() { return consented; }
    String csrfToken() { return csrfToken; }
}
