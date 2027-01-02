package com.stock.api.auth;

import java.util.Optional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

interface UserRepository extends Repository<User, Long> {
    User save(User user);
    Optional<User> findById(Long id);

    @Query(value = """
            SELECT u.* FROM users u JOIN social_accounts s ON s.user_id = u.id
            WHERE s.provider = :provider AND s.provider_user_id = :subject
            """, nativeQuery = true)
    Optional<User> findSocial(@Param("provider") String provider, @Param("subject") String subject);

    @Modifying
    @Query(value = """
            INSERT INTO social_accounts (provider, provider_user_id, user_id)
            VALUES (:provider, :subject, :id)
            """, nativeQuery = true)
    void link(@Param("provider") String provider, @Param("subject") String subject, @Param("id") long id);
}
