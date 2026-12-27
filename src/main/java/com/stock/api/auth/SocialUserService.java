package com.stock.api.auth;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("!demo")
class SocialUserService {
    private static final String GOOGLE = "GOOGLE";
    private final UserRepository users;

    SocialUserService(UserRepository users) {
        this.users = users;
    }

    /** 구글 인증을 마친 뒤 검증된 ID 토큰의 sub로만 호출한다. */
    @Transactional
    public Long findOrCreateGoogleUserId(String subject) {
        if (subject == null || subject.isBlank() || subject.length() > 255) {
            throw new IllegalArgumentException("구글 계정 식별자가 올바르지 않습니다.");
        }

        return users.findByProviderAndProviderUserId(GOOGLE, subject)
                .orElseGet(() -> {
                    // 같은 계정의 첫 로그인이 겹쳐도 한 명만 등록하고 같은 ID를 반환한다.
                    users.insertIfAbsent(GOOGLE, subject);
                    return users.findByProviderAndProviderUserId(GOOGLE, subject).orElseThrow();
                }).getId();
    }
}
