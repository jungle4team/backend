package com.stock.api.auth;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class SocialUserServiceTests {
    @Autowired SocialUserService service;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;

    private final String subject = UUID.randomUUID().toString();

    @Test
    void 첫_로그인에_가입하고_재로그인하면_같은_회원_ID를_사용한다() {
        Long id = service.findOrCreateGoogleUserId(subject);

        assertNotNull(id);
        assertEquals(id, service.findOrCreateGoogleUserId(subject));
        assertEquals(id, jdbc.queryForObject("""
                SELECT id FROM users
                WHERE provider = 'GOOGLE' AND provider_user_id = ?
                  AND created_at IS NOT NULL AND kis_connected_at IS NULL
                """, Long.class, subject));
    }

    @Test
    void 다른_구글_계정과_다른_제공자의_계정을_구분한다() {
        users.insertIfAbsent("OTHER", subject);
        Long other = users.findByProviderAndProviderUserId("OTHER", subject).orElseThrow().getId();
        Long google = service.findOrCreateGoogleUserId(subject);

        assertNotEquals(other, google);
        assertNotEquals(google, service.findOrCreateGoogleUserId("other-" + subject));
    }

    @Test
    void 중복_등록을_시도해도_기존_회원이_유지된다() {
        Long id = service.findOrCreateGoogleUserId(subject);
        users.insertIfAbsent("GOOGLE", subject);
        assertEquals(id, service.findOrCreateGoogleUserId(subject));
    }

    @Test
    void 식별자가_유효하지_않으면_등록하지_않는다() {
        assertThrows(IllegalArgumentException.class, () -> service.findOrCreateGoogleUserId(null));
        assertThrows(IllegalArgumentException.class, () -> service.findOrCreateGoogleUserId(" "));
        assertThrows(IllegalArgumentException.class, () -> service.findOrCreateGoogleUserId("a".repeat(256)));
    }
}
