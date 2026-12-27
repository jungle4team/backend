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
                SELECT id FROM users JOIN social_accounts ON users.id = social_accounts.user_id
                WHERE provider = 'GOOGLE' AND provider_user_id = ?
                  AND created_at IS NOT NULL AND kis_connected_at IS NULL AND status = 'PENDING'
                """, Long.class, subject));
    }

    @Test
    void 다른_구글_계정과_다른_제공자의_계정을_구분한다() {
        Long other = users.save(new User()).getId();
        users.link("OTHER", subject, other);
        Long google = service.findOrCreateGoogleUserId(subject);

        assertNotEquals(other, google);
        assertNotEquals(google, service.findOrCreateGoogleUserId("other-" + subject));
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void simultaneousFirstLoginsCreateOnlyOneMember() throws Exception {
        var start = new java.util.concurrent.CyclicBarrier(6);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts = java.util.stream.IntStream.range(0, 6).mapToObj(i -> pool.submit(() -> {
                start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return service.findOrCreateGoogleUserId(subject);
            })).toList();
            Long id = attempts.getFirst().get();
            for (var attempt : attempts) assertEquals(id, attempt.get());
            assertEquals(1, jdbc.queryForObject(
                    "SELECT count(*) FROM social_accounts WHERE provider = 'GOOGLE' AND provider_user_id = ?",
                    Integer.class, subject));
        } finally {
            jdbc.update("DELETE FROM users WHERE id IN (SELECT user_id FROM social_accounts WHERE provider_user_id=?)",
                    subject);
        }
    }

    @Test
    void 식별자가_유효하지_않으면_등록하지_않는다() {
        assertThrows(IllegalArgumentException.class, () -> service.findOrCreateGoogleUserId(null));
        assertThrows(IllegalArgumentException.class, () -> service.findOrCreateGoogleUserId(" "));
        assertThrows(IllegalArgumentException.class, () -> service.findOrCreateGoogleUserId("a".repeat(256)));
    }
}
