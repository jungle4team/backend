package com.stock.api.auth;

/** 다른 패키지의 MockMvc 테스트에서 로그인 세션 값을 만든다. */
public final class TestSessions {
    private TestSessions() {}

    public static AccountSession of(long userId, boolean consented) {
        return new AccountSession(userId, consented);
    }
}
