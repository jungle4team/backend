package com.stock.api.auth;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("!demo")
class SocialUserService {
    private static final String GOOGLE = "GOOGLE";
    private final UserRepository users;
    private final JdbcTemplate db;

    SocialUserService(UserRepository users, JdbcTemplate db) {
        this.users = users;
        this.db = db;
    }

    /** 구글 인증을 마친 뒤 검증된 ID 토큰의 sub로만 호출한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Long findOrCreateGoogleUserId(String subject) {
        return login(subject).getId();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public User login(String subject) {
        if (subject == null || subject.isBlank() || subject.length() > 255) {
            throw new IllegalArgumentException("구글 계정 식별자가 올바르지 않습니다.");
        }

        // 최초 요청끼리만 직렬화한다. 잠금 대기 후 새 문장에서 커밋된 연결을 다시 확인한다.
        return users.findSocial(GOOGLE, subject).orElseGet(() -> {
            db.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                    rs -> { }, "GOOGLE:" + subject);
            return users.findSocial(GOOGLE, subject).orElseGet(() -> {
                User user = users.save(new User());
                users.link(GOOGLE, subject, user.getId());
                return user;
            });
        });
    }
}
