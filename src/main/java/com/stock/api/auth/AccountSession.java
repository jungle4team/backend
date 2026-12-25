package com.stock.api.auth;

import java.security.SecureRandom;
import java.util.Base64;

/** 로그인 처리에서 검증된 회원과 필수 동의 상태로만 생성한다. 요청 본문으로 받지 않는다. */
public final class AccountSession {
    public static final String ATTRIBUTE = "authenticatedAccountSession";
    private final long userId;
    private final boolean consented;
    private final String csrfToken;

    AccountSession(long userId, boolean consented) {
        if (userId <= 0) throw new IllegalArgumentException();
        this.userId = userId;
        this.consented = consented;
        byte[] token = new byte[32];
        new SecureRandom().nextBytes(token);
        this.csrfToken = Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }

    public long userId() { return userId; }
    boolean consented() { return consented; }
    String csrfToken() { return csrfToken; }
}
